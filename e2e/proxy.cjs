// A small reverse proxy for the E2E: /api and /api/* go to the backend under test, everything else to Next.js.
// Requests and responses are streamed as they are (Host is not rewritten, redirects are not followed).
const http = require('node:http')

function isApi(url) {
  return url === '/api' || url.startsWith('/api/') || url.startsWith('/api?')
}

function startProxy({ port, backendUrl, nextUrl }) {
  const backend = new URL(backendUrl)
  const next = new URL(nextUrl)
  const server = http.createServer((req, res) => {
    const target = isApi(req.url) ? backend : next
    const headers = { ...req.headers }
    // Like `next start`, record the client address: Better Auth's rate limit reads x-forwarded-for.
    const client = req.socket.remoteAddress
    if (client) headers['x-forwarded-for'] = headers['x-forwarded-for'] ? `${headers['x-forwarded-for']}, ${client}` : client
    const upstream = http.request(
      { hostname: target.hostname, port: target.port, method: req.method, path: req.url, headers, agent: false },
      (up) => {
        res.writeHead(up.statusCode, up.statusMessage, up.rawHeaders)
        up.pipe(res)
      },
    )
    upstream.on('error', () => {
      if (!res.headersSent) { res.statusCode = 502; res.end('Bad Gateway') } else res.destroy()
    })
    res.on('close', () => upstream.destroy())
    req.pipe(upstream)
  })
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
