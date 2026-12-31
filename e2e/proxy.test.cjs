const test = require('node:test')
const assert = require('node:assert/strict')
const http = require('node:http')
const net = require('node:net')
const { startProxy } = require('./proxy.cjs')

function listen(server) {
  return new Promise((resolve) => server.listen(0, '127.0.0.1', () => resolve(server.address().port)))
}
function close(server) {
  return new Promise((resolve) => { server.closeAllConnections?.(); server.close(() => resolve()) })
}
/** A server that answers with its own name and the path it was asked for. */
function named(name, handler) {
  return http.createServer(handler || ((req, res) => { res.end(`${name} ${req.url}`) }))
}
function get(url, headers = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request(url, { headers, agent: false }, (res) => {
      const chunks = []
      res.on('data', (c) => chunks.push(c))
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks).toString() }))
    })
    req.on('error', reject)
    req.end()
  })
}
async function text(url) { return (await get(url)).body }

async function setup(backendHandler) {
  const backend = named('backend', backendHandler)
  const next = named('next')
  const backendPort = await listen(backend)
  const nextPort = await listen(next)
  const proxy = await startProxy({ port: 0, backendUrl: `http://127.0.0.1:${backendPort}`, nextUrl: `http://127.0.0.1:${nextPort}` })
  const proxyUrl = `http://127.0.0.1:${proxy.address().port}`
  return { proxyUrl, close: () => Promise.all([close(proxy), close(backend), close(next)]) }
}

test('/api goes to the backend, everything else to Next.js', async () => {
  const s = await setup()
  try {
    assert.equal(await text(`${s.proxyUrl}/api/health`), 'backend /api/health')
    assert.equal(await text(`${s.proxyUrl}/api`), 'backend /api')
    assert.equal(await text(`${s.proxyUrl}/home?x=1`), 'next /home?x=1')
    assert.equal(await text(`${s.proxyUrl}/apix`), 'next /apix')
  } finally { await s.close() }
})

test('headers, status, Set-Cookie and redirects pass through unchanged', async () => {
  let seen
  const s = await setup((req, res) => {
    seen = req.headers
    res.statusCode = 302
    res.setHeader('Location', '/elsewhere')
    res.setHeader('Set-Cookie', ['a=1; Path=/', 'b=2; Path=/; HttpOnly'])
    res.end()
  })
  try {
    const r = await get(`${s.proxyUrl}/api/x`, { Cookie: 'k=v', Origin: 'http://example.test', Host: 'typle.example' })
    assert.equal(r.status, 302)
    assert.equal(r.headers.location, '/elsewhere')
    assert.deepEqual(r.headers['set-cookie'], ['a=1; Path=/', 'b=2; Path=/; HttpOnly'])
    assert.equal(seen.cookie, 'k=v')
    assert.equal(seen.origin, 'http://example.test')
    assert.equal(seen.host, 'typle.example')
  } finally { await s.close() }
})

test('X-Forwarded-For carries the client address', async () => {
  let seen
  const s = await setup((req, res) => { seen = req.headers['x-forwarded-for']; res.end('ok') })
  try {
    await get(`${s.proxyUrl}/api/x`)
    assert.match(seen, /^(::ffff:)?127\.0\.0\.1$/)
    // A test's own address is not added to.
    await get(`${s.proxyUrl}/api/x`, { 'X-Forwarded-For': 'ip-test' })
    assert.equal(seen, 'ip-test')
  } finally { await s.close() }
})

test('a backend that is down is a 502', async () => {
  // Reserve a port, then free it, so that nothing listens there.
  const probe = net.createServer()
  const dead = await listen(probe)
  await close(probe)
  const next = named('next')
  const nextPort = await listen(next)
  const proxy = await startProxy({ port: 0, backendUrl: `http://127.0.0.1:${dead}`, nextUrl: `http://127.0.0.1:${nextPort}` })
  try {
    const r = await get(`http://127.0.0.1:${proxy.address().port}/api/x`)
    assert.equal(r.status, 502)
  } finally { await Promise.all([close(proxy), close(next)]) }
})

test('the proxy keeps its connections to Next.js and the backend open between requests', async () => {
  // One connection per request leaves each closed one in TIME_WAIT on the proxy's side; a whole run then uses up the
  // local ports (EADDRNOTAVAIL) on a fast machine. Each client here asks for its own connection to be closed
  // (agent: false sends Connection: close), which is the client's business, not the proxy's.
  const connections = { backend: 0, next: 0 }
  const backend = named('backend')
  const next = named('next')
  backend.on('connection', () => { connections.backend++ })
  next.on('connection', () => { connections.next++ })
  const backendPort = await listen(backend)
  const nextPort = await listen(next)
  const proxy = await startProxy({ port: 0, backendUrl: `http://127.0.0.1:${backendPort}`, nextUrl: `http://127.0.0.1:${nextPort}` })
  const proxyUrl = `http://127.0.0.1:${proxy.address().port}`
  try {
    for (let i = 0; i < 3; i++) {
      assert.equal(await text(`${proxyUrl}/home?i=${i}`), `next /home?i=${i}`)
      assert.equal(await text(`${proxyUrl}/api/x?i=${i}`), `backend /api/x?i=${i}`)
    }
    assert.deepEqual(connections, { backend: 1, next: 1 })
  } finally { await Promise.all([close(proxy), close(backend), close(next)]) }
})
