#!/usr/bin/env node
// Writes server/internal/workspace/testdata/demo-workspace.json: the workspace typle-r's demoWorkspace
// (src/server/demoWorkspace.ts) makes at 2026-11-25T03:00:00Z, so that the Go port (server/internal/workspace/demo.go)
// is checked against the real thing.
//
// Usage: node scripts/make-demo-fixture.cjs <typle-r checkout with node_modules>
// Nothing is written to the typle-r checkout. Its TypeScript is loaded as its unit tests load it (tests/register.cjs),
// with the `@/` alias of its imports (if any) mapped to its src/.
'use strict'

const fs = require('node:fs')
const path = require('node:path')
const Module = require('node:module')

const NOW = '2026-11-25T03:00:00Z'

function main () {
  const checkout = process.argv[2]
  if (!checkout) throw new Error('usage: node scripts/make-demo-fixture.cjs <typle-r checkout>')
  const root = path.resolve(checkout)
  const resolve = Module._resolveFilename
  Module._resolveFilename = function (request, ...rest) {
    return resolve.call(this, request.startsWith('@/') ? path.join(root, 'src', request.slice(2)) : request, ...rest)
  }
  require(path.join(root, 'tests', 'register.cjs'))
  const { demoWorkspace } = require(path.join(root, 'src', 'server', 'demoWorkspace.ts'))
  // JSON.stringify drops undefined, as the app's own save would. The ids of the records are fixed (demo-git-1, ...), so
  // nothing random needs removing.
  const workspace = JSON.parse(JSON.stringify(demoWorkspace(new Date(NOW))))
  const out = path.join(__dirname, '..', 'server', 'internal', 'workspace', 'testdata', 'demo-workspace.json')
  fs.mkdirSync(path.dirname(out), { recursive: true })
  fs.writeFileSync(out, JSON.stringify({ now: NOW, ...workspace }, null, 2) + '\n')
  console.log(`wrote ${path.relative(process.cwd(), out)}`)
}

main()
