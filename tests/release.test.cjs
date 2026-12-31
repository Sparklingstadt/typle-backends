const assert = require('node:assert/strict')
const { execFileSync, spawnSync } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { test } = require('node:test')

// scripts/release.sh against repositories made here and a gh that only writes down how it was called.
const git = (cwd, ...args) => execFileSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@example.test', ...args], { cwd, encoding: 'utf8' }).trim()

function setUp(t, { version = 'v1.2.3', releases = '', refs } = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'release-'))
  t.after(() => fs.rmSync(dir, { recursive: true }))
  const [typle, root, bin] = ['typle', 'root', 'bin'].map(name => path.join(dir, name))
  for (const repository of [typle, root]) {
    fs.mkdirSync(repository)
    git(repository, 'init', '-q')
    git(repository, 'commit', '-q', '--allow-empty', '-m', 'first')
  }
  git(typle, 'tag', '-a', 'v1.2.3', '-m', 'annotated')
  const commit = git(typle, 'rev-parse', 'HEAD')
  git(root, 'remote', 'add', 'origin', root)
  fs.mkdirSync(path.join(root, '.github/workflows'), { recursive: true })
  fs.mkdirSync(path.join(root, 'scripts'))
  fs.copyFileSync(path.join(__dirname, '../scripts/release.sh'), path.join(root, 'scripts/release.sh'))
  fs.writeFileSync(path.join(root, 'TYPLE_VERSION'), `${version}\n`)
  fs.writeFileSync(path.join(root, '.github/workflows/ci.yml'),
    (refs ?? [commit, commit]).map(ref => `          repository: Sparklingstadt/typle\n          ref: ${ref}\n`).join('      - other\n'))
  fs.mkdirSync(bin)
  const log = path.join(dir, 'gh.log')
  fs.writeFileSync(path.join(bin, 'gh'), `#!/bin/sh\nif [ "$2" = list ]; then printf '%s\\n' "$RELEASES"; else printf '%s\\n' "$@" > "$GH_LOG"; fi\n`, { mode: 0o755 })
  return {
    root,
    run(command) {
      const env = { ...process.env, PATH: `${bin}:${process.env.PATH}`, TYPLE_REPOSITORY: typle, RELEASES: releases, GH_LOG: log }
      const result = spawnSync('sh', [path.join(root, 'scripts/release.sh'), command], { env, encoding: 'utf8' })
      return { ok: result.status === 0, text: result.stdout + result.stderr, made: fs.existsSync(log) ? fs.readFileSync(log, 'utf8').split('\n') : null }
    },
  }
}

test('a new version is released on HEAD, and check releases nothing', t => {
  const { root, run } = setUp(t, { releases: 'v1.2.2' })
  assert.deepEqual([run('check').ok, run('check').made], [true, null])
  const { ok, made, text } = run('publish')
  assert.ok(ok, text)
  assert.deepEqual(made.slice(0, 5), ['release', 'create', 'v1.2.3', '--target', git(root, 'rev-parse', 'HEAD')])
})

test('a version released already is left alone', t => {
  const { ok, made } = setUp(t, { releases: 'v1.2.3' }).run('publish')
  assert.deepEqual([ok, made], [true, null])
})

test('a tag without a Release is not taken over', t => {
  const { root, run } = setUp(t)
  git(root, 'tag', 'v1.2.3')
  const { ok, made } = run('publish')
  assert.deepEqual([ok, made], [false, null])
})

test('a version that is not the typle the E2E runs is refused', t => {
  for (const options of [{ version: 'v1.2.4' }, { version: '1.2.3' }, { refs: ['a'.repeat(40)] }, { refs: ['a'.repeat(40), 'b'.repeat(40)] }, { refs: [] }]) {
    const { ok, made } = setUp(t, options).run('publish')
    assert.deepEqual([ok, made], [false, null], JSON.stringify(options))
  }
})
