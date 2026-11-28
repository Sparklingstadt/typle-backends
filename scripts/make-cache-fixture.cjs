#!/usr/bin/env node
// Writes server/internal/session/testdata/compact-cache.json: one session_data cookie value made by Better Auth itself
// (setCookieCache of better-auth/cookies, the "compact" strategy typle-r uses), with the secret, the clock and the session
// it was made from, so that the Go code (server/internal/session/cache.go) is checked against the real thing.
//
// Usage: node scripts/make-cache-fixture.cjs <typle-r checkout with node_modules>
// Nothing is written to the typle-r checkout; Better Auth is only loaded from its node_modules.
'use strict'

const fs = require('node:fs')
const path = require('node:path')
const { createRequire } = require('node:module')
const { pathToFileURL } = require('node:url')

const SECRET = 'typle-fixture-secret'
// 2026-11-28T01:02:03.004Z: Date.now is fixed to it while the value is made.
const NOW = Date.UTC(2026, 10, 28, 1, 2, 3, 4)
const MAX_AGE = 300

async function main () {
  const checkout = process.argv[2]
  if (!checkout) throw new Error('usage: node scripts/make-cache-fixture.cjs <typle-r checkout>')
  const requireFromTypleR = createRequire(path.join(path.resolve(checkout), 'package.json'))
  const load = name => import(pathToFileURL(requireFromTypleR.resolve(name)).href)
  const { betterAuth } = await load('better-auth')
  const { setCookieCache } = await load('better-auth/cookies')
  const version = JSON.parse(fs.readFileSync(path.join(path.resolve(checkout), 'node_modules', 'better-auth', 'package.json'), 'utf8')).version

  const auth = betterAuth({
    secret: SECRET,
    baseURL: 'http://127.0.0.1:3101',
    // typle-r has a database, with which the strategy is "compact" by default; without one (as here) Better Auth would
    // default to "jwe" (createAuthContext), so it is named.
    session: { cookieCache: { enabled: true, maxAge: MAX_AGE, strategy: 'compact' } },
  })
  const context = await auth.$context

  // The rows as Better Auth's adapter gives them (transformOutput walks the table's fields in order, with id last).
  const session = {
    expiresAt: new Date(NOW + 30 * 24 * 60 * 60 * 1000),
    token: 'Zq3kV8wXo1pN6tYb2cR9sL4mA7dF0gHj',
    createdAt: new Date(NOW - 60 * 1000),
    updatedAt: new Date(NOW - 60 * 1000),
    ipAddress: null,
    userAgent: 'Mozilla/5.0 "test" \\ agent',
    userId: 'github:4242',
    id: 'session-id-1',
  }
  const user = {
    // Characters JSON.stringify leaves as they are (Go's encoding/json would escape them) and ones it escapes.
    name: 'テスト <a&b>   "q" \\ \t\u0001',
    email: 'github:4242@users.invalid',
    emailVerified: true,
    image: 'https://avatars.example/u/4242?v=4&s=40',
    createdAt: new Date(NOW - 24 * 60 * 60 * 1000),
    updatedAt: new Date(NOW - 60 * 60 * 1000),
    id: 'github:4242',
  }

  const set = []
  const ctx = {
    context,
    headers: new Headers(),
    // The request has no cookies (setCookieCache looks for an account_data cookie, as betterAuth() without a database
    // stores the account in a cookie).
    getCookie () { return null },
    setCookie (name, value, attributes) { set.push({ name, value, attributes }) },
  }
  const realNow = Date.now
  Date.now = () => NOW
  try {
    await setCookieCache(ctx, { session, user }, false)
  } finally {
    Date.now = realNow
  }
  if (set.length !== 1) throw new Error(`expected one cookie, got ${JSON.stringify(set)}`)

  const fixture = {
    betterAuth: version,
    secret: SECRET,
    now: NOW,
    maxAge: MAX_AGE,
    session: JSON.parse(JSON.stringify(session)),
    user: JSON.parse(JSON.stringify(user)),
    cookie: set[0],
  }
  const out = path.join(__dirname, '..', 'server', 'internal', 'session', 'testdata', 'compact-cache.json')
  fs.mkdirSync(path.dirname(out), { recursive: true })
  fs.writeFileSync(out, JSON.stringify(fixture, null, 2) + '\n')
  console.log(`wrote ${path.relative(process.cwd(), out)}`)
}

main().catch(error => {
  console.error(error)
  process.exit(1)
})
