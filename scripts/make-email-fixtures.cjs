#!/usr/bin/env node
// Writes tests/generated/email-login.json and tests/generated/weekly-report.json: what typle-r's own code answers for
// the email login and the weekly report (src/lib/emailLogin.ts, returnPath.ts and weeklyReport.ts; src/server/limits.ts,
// mail.ts and weeklyReportMail.ts), so that Go, Kotlin and Rails are checked against the real thing.
//
// Usage: node scripts/make-email-fixtures.cjs <typle-r checkout with node_modules>   (the Node.js version of typle-r)
// Nothing is written to the typle-r checkout; its TypeScript is loaded as its unit tests load it (tests/register.cjs).
'use strict'

const fs = require('node:fs')
const path = require('node:path')
const Module = require('node:module')
const { scryptSync } = require('node:crypto')

const SECRET = 'fixture secret of the email login, 32+ characters'

function typle (checkout) {
  const root = path.resolve(checkout)
  const resolve = Module._resolveFilename
  Module._resolveFilename = function (request, ...rest) {
    return resolve.call(this, request.startsWith('@/') ? path.join(root, 'src', request.slice(2)) : request, ...rest)
  }
  require(path.join(root, 'tests', 'register.cjs'))
  return { root, load: file => require(path.join(root, 'src', file)) }
}

const pairs = (inputs, answer) => inputs.map(input => ({ input, output: answer(input) }))

function emailLogin ({ root, load }, jose, password) {
  const { realEmail, passwordProblem } = load('lib/emailLogin.ts')
  const { returnPath } = load('lib/returnPath.ts')
  const { clientIp } = load('server/limits.ts')
  const { verifyMail, resetMail, registeredMail, mailLocale } = load('server/mail.ts')
  const { isTimeZone, lastEndedWeek } = load('lib/weeklyReport.ts')
  const { locales } = load('i18n/config.ts')
  const request = headers => new Request('http://localhost/', { headers })
  const link = 'https://typle.example/verified?returnTo=%2Fhome#token=a$&b$1$$c'
  const hashes = [['first password 1!', '00112233445566778899aabbccddeeff'], ['ﾊﾟｽﾜｰﾄﾞabc123!①', 'ffeeddccbbaa99887766554433221100'], ['é 1!'.repeat(20), 'a0a1a2a3a4a5a6a7a8a9aaabacadaeaf']]
    .map(([text, salt]) => ({ password: text, hash: `${salt}:${scryptSync(text.normalize('NFKC'), salt, 64, { N: 16384, r: 16, p: 1, maxmem: 128 * 16384 * 16 * 2 }).toString('hex')}` }))
  return Promise.all(hashes.map(({ hash, password: text }) => password.verifyPassword(hash, text))).then(async verified => {
    if (!verified.every(Boolean)) throw new Error('Better Auth does not verify these hashes')
    const issuedAt = 1798000000
    const token = await new jose.SignJWT({ email: 'someone+a@example.test', userId: 'email:7f8f1d2e-0000-4000-8000-000000000001' })
      .setProtectedHeader({ alg: 'HS256' }).setIssuedAt(issuedAt).setExpirationTime(issuedAt + 86400).sign(new TextEncoder().encode(SECRET))
    return {
      realEmail: pairs(['a@b.c', '  Someone@Example.TEST ', '\ufeffa@b.co\u3000', 'a@b', 'a b@c.d', 'a@b@c.d', 'a@b.', 'a@.b', 'a@..b', '@b.c', 'x@users.invalid', 'x@USERS.INVALID', 'x@invalid.co',
        'İ@example.com', 'ΑΣ@example.com', `${'a'.repeat(249)}@b.cd`, `${'a'.repeat(250)}@b.cd`, `${'😀'.repeat(124)}a@b.cd`, '日本@例え.テスト', 'a\u0085@b.c', 'a\u00a0@b.c', ''], realEmail),
      passwordProblem: pairs(['first password 1!', 'abcdefg1!', 'abcdefgh1!', 'password 1234', '1234567890!', 'abcdefghij!', 'abcdefghi1', 'あいうえおかきく1!', 'abcdefgh1、', 'abcdefgh1€', 'abcdefgh１!',
        `${'a'.repeat(126)}1!`, `${'a'.repeat(127)}1!`, '😀😀😀😀1a', '😀😀😀😀1ab'], passwordProblem),
      returnPath: pairs(['/', '/home', '/edit?q=a\'(b)*!~', '/edit?q=日本語&x="<>#`{}|^', '/a b/日本?c d#e f', '/a/../b/./c', '/a/%2e%2E/b', '/a/..', '/a/.', '//evil.example', '/.//evil.example', '/..//evil.example', '/\\evil', '/a\tb',
        'home', '', 'https://evil.example/', '/a?b=%zz%41', '/a"<>`{}|^[]\'', '/a#"<>`{}|^[]\'', '/a?"<>`{}|^[]\'', '/a ', '/a?b ', '/a#b ', '/?', '/#', '/a?#', '/a//b', '/😀?😀#😀', '/a;b=c@d:e', '///evil', '/a\u007f', '/a\u0085'], returnPath),
      clientIp: pairs([null, '', ' , ', '203.0.113.5', '1.1.1.1, 203.0.113.5', '203.0.113.5, ', '2001:db8:1:2:3:4:5:6', '2001:0DB8::1', '::1', '::ffff:192.0.2.1', '::FFFF:c000:0201', '64:ff9b::192.0.2.1', 'fe80::1%eth0', 'not an ip', 'ip-e2e1', '999.1.1.1', '[::1]'],
        value => clientIp(request(value === null ? {} : { 'x-forwarded-for': value }))),
      mailLocale: pairs([null, 'NEXT_LOCALE=en', 'a=b; NEXT_LOCALE=zh-TW; c=d', 'NEXT_LOCALE=xx', 'NEXT_LOCALE=xx; NEXT_LOCALE=fr', 'NEXT_LOCALE="en"', ' NEXT_LOCALE=ru=x', 'NEXT_LOCALE = en'],
        value => mailLocale(request(value === null ? {} : { cookie: value }))),
      passwords: hashes,
      token: { secret: SECRET, issuedAt, email: 'someone+a@example.test', userId: 'email:7f8f1d2e-0000-4000-8000-000000000001', token },
      mails: { link, ...Object.fromEntries(locales.map(locale => [locale, { verify: verifyMail(locale, link), reset: resetMail(locale, link), registered: registeredMail(locale, link) }])) },
      timeZones: pairs(['UTC', 'Asia/Tokyo', 'America/New_York', 'Pacific/Kiritimati', 'Asia/Kathmandu', 'Asia/Calcutta', '+09:00', '-03:30', 'Mars/Base', '', 'Local', '../etc/passwd', 'a'.repeat(101)], isTimeZone),
      lastEndedWeek: [['2026-12-27T14:59:59Z', 'Asia/Tokyo'], ['2026-12-27T15:00:00Z', 'Asia/Tokyo'], ['2026-12-28T04:59:59Z', 'America/New_York'], ['2026-12-28T05:00:00Z', 'America/New_York'], ['2027-01-03T10:00:00Z', 'Pacific/Kiritimati'],
        ['2027-01-03T09:59:59Z', 'Pacific/Kiritimati'], ['2026-03-01T12:00:00Z', 'UTC'], ['2026-12-27T14:59:59Z', '+09:00'], ['2026-12-27T15:00:00Z', '+09:00']].map(([now, timeZone]) => ({ now, timeZone, week: lastEndedWeek(new Date(now), timeZone) })),
    }
  })
}

function weeklyReports ({ load }) {
  const { weeklyReport, addDaysTo } = load('lib/weeklyReport.ts')
  const { weeklyReportMail } = load('server/weeklyReportMail.ts')
  const { locales } = load('i18n/config.ts')
  const links = { home: 'https://typle.example/home', stop: 'https://typle.example/unsubscribe#token=7f8f1d2e-0000-4000-8000-000000000001', oneClick: 'https://typle.example/api/unsubscribe?token=7f8f1d2e-0000-4000-8000-000000000001' }
  const word = (input, display = input) => ({ display, input, annotation: '' })
  const record = (id, date, time, rest = {}) => ({ id, date, time, ...rest })
  const list = (id, name, words, records) => ({ id, name, createdAt: '2026-01-01', words, records })
  const lists = [
    list('one', 'Git & <b>"commands"</b>', [word('git push'), word('git pull', 'git\n  pull '), word("it's")], [
      record('r1', '2026-12-20T14:59:59.999Z', 61.4, { accuracy: 98.25, mistakes: 1, missed: [{ word: 'git push', count: 1 }] }),
      record('r2', '2026-12-20T15:00:00.000Z', 30.5, { accuracy: 97.35, missed: [{ word: 'git pull', count: 3 }, { word: 'gone', count: 9 }] }),
      record('r3', '2026-12-23T03:00:00.000Z', 3725.6, { accuracy: 88.8, mode: 'recall', missed: [{ word: 'git push', count: 2 }, { word: 'git pull', count: 1 }] }),
      record('r4', '2026-12-27T14:59:59.000Z', 10, { missed: [{ word: "it's", count: 2 }] }),
      record('r5', '2026-12-27T15:00:00.000Z', 500, { accuracy: 100 }),
    ]),
    list('two', '中国語\n 単語', [word('nihao', '你好')], [
      record('r6', '2026-12-24T23:59:00.000Z', 20, { accuracy: 50.05, mode: 'writing', missed: [{ word: 'nihao', count: 7 }] }),
      record('r7', '2026-12-24T23:59:00.000Z', 0.2, { accuracy: 50, missed: [{ word: 'nihao', count: 2 }] }),
      record('r8', '2026/12/13', 40, { accuracy: 90 }),
    ]),
    ...['three', 'four', 'five'].map((id, n) => list(id, id, [word(id)], Array.from({ length: n + 1 }, (_, at) => record(`${id}${at}`, '2026-12-22T00:00:00Z', 60, { accuracy: 99, missed: [{ word: id, count: n + 1 }] })))),
    list('six', 'not practised', [word('x')], []),
  ]
  const reports = [['2026-12-21', 'Asia/Tokyo'], ['2026-12-14', 'Asia/Tokyo'], ['2026-12-21', 'America/New_York'], ['2026-12-28', 'UTC'], ['2026-06-01', 'UTC']]
    .map(([week, timeZone]) => ({ week, timeZone, report: weeklyReport(lists, week, timeZone) }))
  const mailOf = (report, whole) => ({ report, mails: Object.fromEntries(locales.map(locale => {
    const { subject, text, html, headers } = weeklyReportMail(report, locale, links)
    return [locale, whole ? { subject, text, html, headers } : { subject, text }]
  })) })
  const made = (n, week) => ({ week, count: [1, 2, 5, 11, 21, 22, 25, 101, 1000, 1234, 12345, 1000000][n], seconds: [1, 59.5, 60, 61, 3599.6, 3600, 7384, 45296, 59, 119.4, 3661, 360000][n], days: n % 7 + 1, accuracy: [null, 100, 99.95, 0, 12.34, 98.25, 97.05, 50, 66.666, 88.8, 1, 33.333][n],
    previous: n % 4 === 0 ? null : { count: [0, 5, 5, 1, 0, 22, 1025, 1, 1000, 34, 1, 1][n], seconds: [0, 59.5, 0.4, 7384, 0, 1, 1, 9e4, 59, 3600, 3661.4, 1][n], days: n % 5 + 1, accuracy: n % 3 ? 97.349 : null },
    daySeconds: Array.from({ length: 7 }, (_, day) => [0, 29, 60, 91, 150, 3600, 90061][(day + n) % 7]), lists: [{ name: `List ${n}`, count: n + 1 }], words: n % 2 ? [] : [{ text: "a'b", count: 1 }, { text: 'c', count: 2 }] })
  // A Monday in each month, so that every name of a month and of a day is there.
  const months = Array.from({ length: 12 }, (_, n) => {
    const first = `2026-${String(n + 1).padStart(2, '0')}-01`
    return addDaysTo(first, (8 - (new Date(`${first}T00:00:00Z`).getUTCDay() || 7)) % 7)
  })
  return { links, lists, reports, mails: [mailOf(reports[0].report, true), ...months.map((week, n) => mailOf(made(n, week), n === 0))] }
}

async function main () {
  const checkout = process.argv[2]
  if (!checkout) throw new Error('usage: node scripts/make-email-fixtures.cjs <typle-r checkout>')
  const app = typle(checkout)
  const from = Module.createRequire(path.join(app.root, 'node_modules', 'better-auth', 'package.json'))
  const load = async name => import(require('node:url').pathToFileURL(from.resolve(name)).href)
  const out = path.join(__dirname, '..', 'tests', 'generated')
  fs.mkdirSync(out, { recursive: true })
  const write = (name, value) => fs.writeFileSync(path.join(out, name), JSON.stringify(value, null, 1) + '\n')
  write('email-login.json', await emailLogin(app, await load('jose'), await load('@better-auth/utils/password')))
  write('weekly-report.json', weeklyReports(app))
  console.log('wrote tests/generated/email-login.json and tests/generated/weekly-report.json')
}

main().catch(error => { console.error(error); process.exitCode = 1 })
