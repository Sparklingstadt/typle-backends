#!/bin/sh
# The GitHub Releases of this repository have the version of typle that the backends match (TYPLE_VERSION).
#   scripts/release.sh check    TYPLE_VERSION names the typle commit the E2E of .github/workflows/ci.yml runs
#   scripts/release.sh publish  also makes the Release of HEAD, unless there is one of that version already
# CI runs check on every pull request, and publish on main once every other job has passed. A tag is never moved.
set -eu
cd "$(dirname "$0")/.."
command=${1:?usage: scripts/release.sh check|publish}
version=$(cat TYPLE_VERSION)
printf '%s\n' "$version" | grep -Eqx 'v[0-9]+\.[0-9]+\.[0-9]+' || { echo "TYPLE_VERSION is no version: $version" >&2; exit 1; }

# The typle commits the E2E jobs check out: one, the same in each.
commit=$(sed -n '/repository: Sparklingstadt\/typle$/{n;s/^ *ref: //p;}' .github/workflows/ci.yml | sort -u)
printf '%s\n' "$commit" | grep -Eqx '[0-9a-f]{40}' && [ "$(printf '%s\n' "$commit" | wc -l)" -eq 1 ] ||
  { echo "the E2E jobs do not run one typle commit: $commit" >&2; exit 1; }

# An annotated tag is followed to its commit (the ^{} line, which comes last).
tagged=$(git ls-remote "${TYPLE_REPOSITORY:-https://github.com/Sparklingstadt/typle}" "refs/tags/$version" "refs/tags/$version^{}" | tail -n 1 | cut -f 1)
[ "$tagged" = "$commit" ] || { echo "typle $version is ${tagged:-no tag}, but the E2E runs $commit" >&2; exit 1; }
echo "typle $version is $commit"
case $command in
check) exit 0 ;;
publish) ;;
*) echo "unknown command: $command" >&2; exit 1 ;;
esac

releases=$(gh release list --limit 1000 --json tagName --jq '.[].tagName')
if printf '%s\n' "$releases" | grep -Fqx "$version"; then
  echo "$version is released already"
  exit 0
fi
if [ -n "$(git ls-remote origin "refs/tags/$version")" ]; then
  echo "the tag $version is there without a Release: make the Release by hand, or delete the tag" >&2
  exit 1
fi
gh release create "$version" --target "$(git rev-parse HEAD)" --title "$version" --latest --generate-notes \
  --notes "[typle $version](https://github.com/Sparklingstadt/typle/releases/tag/$version) に合わせた版です。"
