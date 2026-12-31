// A small reverse proxy for the E2E: /api and /api/* go to the backend under test, everything else to Next.js.
// Requests and responses are streamed as they are (Host is not rewritten, redirects are not followed), except the
// hop-by-hop Connection and Keep-Alive headers: the proxy keeps its own connections to Next.js and the backend open and
// reuses them, as one connection per request leaves each closed one in TIME_WAIT on the proxy's side, and a whole run then
// uses up the local ports (EADDRNOTAVAIL) on a fast machine.
const http = require('node:http')

const hopByHop = new Set(['connection', 'keep-alive', 'proxy-connection'])

function isApi(url) {
  return url === '/api' || url.startsWith('/api/') || url.startsWith('/api?')
}

function startProxy({ port, backendUrl, nextUrl }) {
  const backend = new URL(backendUrl)
  const next = new URL(nextUrl)
  // Free sockets time out below Next.js's 5 s keep-alive, so one the server is about to close is not reused.
  const agent = new http.Agent({ keepAlive: true, timeout: 4000 })
  const server = http.createServer((req, res) => {
    const target = isApi(req.url) ? backend : next
    const headers = { ...req.headers }
    for (const name of hopByHop) delete headers[name]
    // Like `next start`, record the client address: Better Auth's rate limit reads x-forwarded-for. A spec that names its
    // own (email-login.spec.ts) keeps it as it is: the email login's limits go by the last address, which would be this
    // proxy's client, the same for every test.
    const client = req.socket.remoteAddress
    if (client && !headers['x-forwarded-for']) headers['x-forwarded-for'] = client
    const upstream = http.request(
      { hostname: target.hostname, port: target.port, method: req.method, path: req.url, headers, agent },
      (up) => {
        const raw = []
        for (let i = 0; i < up.rawHeaders.length; i += 2) {
          if (!hopByHop.has(up.rawHeaders[i].toLowerCase())) raw.push(up.rawHeaders[i], up.rawHeaders[i + 1])
        }
        res.writeHead(up.statusCode, up.statusMessage, raw)
        up.pipe(res)
      },
    )
    upstream.on('error', () => {
      if (!res.headersSent) { res.statusCode = 502; res.end('Bad Gateway') } else res.destroy()
    })
    // A client that leaves before the whole answer came ends the upstream request too; a finished one keeps its connection.
    res.on('close', () => { if (!res.writableFinished) upstream.destroy() })
    req.pipe(upstream)
  })
  server.on('close', () => agent.destroy())
  return new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(port, '127.0.0.1', () => resolve(server))
  })
}

module.exports = { startProxy }

if (require.main === module) {
  startProxy({
    port: Number(process.env.PORT || 3101),
    backendUrl: process.env.TYPLE_E2E_BACKEND_URL || 'http://127.0.0.1:3110',
    nextUrl: process.env.TYPLE_E2E_NEXT_URL || 'http://127.0.0.1:3102',
  }).then((s) => console.log(`proxy listening on ${s.address().port}`))
}
