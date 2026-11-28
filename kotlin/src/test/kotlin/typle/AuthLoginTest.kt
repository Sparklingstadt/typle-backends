package typle

import org.junit.jupiter.api.Assumptions.assumeTrue
import typle.auth.CookieCache
import typle.auth.SessionRow
import typle.auth.UserRow
import typle.server.AuthStore
import typle.server.Database
import typle.server.DatabaseAuthStore
import typle.server.Response
import typle.server.SessionAndUser
import typle.server.Sessions
import typle.server.execute
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// server/internal/web/auth_login_test.go and auth_ratelimit_test.go: POST /api/auth/sign-in/local and sign-in/demo, and
// the rate limit in front of every /api/auth path.

/** A database of users and the sessions made for them, as the login's store calls answer them. */
open class UserStore : RowStore() {
    val users = LinkedHashMap<String, UserRow>()
    val made = ArrayList<SessionRow>()
    var createUserError: Exception? = null
    var createError: Exception? = null
    var findUserError: Exception? = null
    var creates = 0

    override fun findUser(id: String): UserRow? {
        findUserError?.let { throw it }
        return users[id]
    }

    override fun createUser(user: UserRow): UserRow {
        creates++
        createUserError?.let { throw it }
        return user.copy(createdAt = authNow, updatedAt = authNow).also { users[user.id] = it }
    }

    override fun createSession(userId: String, expiresAt: Instant, ip: String, userAgent: String): SessionRow {
        createError?.let { throw it }
        val n = made.size
        return SessionRow(id = "id$n", token = "token$n", userId = userId, expiresAt = expiresAt, createdAt = authNow, updatedAt = authNow,
            ipAddress = ip, userAgent = userAgent).also { made += it }
    }
}

private const val DEMO_ANSWER = """{"user":{"id":"demo:shared","name":"デモアカウント","image":""}}"""
private const val LOCAL_ANSWER = """{"user":{"id":"github:0","name":"ローカル練習用","image":""}}"""
private const val CROSS_SITE = """{"message":"Cross-site navigation login blocked. This request appears to be a CSRF attack.","code":"CROSS_SITE_NAVIGATION_LOGIN_BLOCKED"}"""
private const val INVALID = """{"message":"Invalid origin","code":"INVALID_ORIGIN"}"""
private const val MISSING = """{"message":"Missing or null Origin","code":"MISSING_OR_NULL_ORIGIN"}"""

private val loginsOn = mapOf("LOCAL_DEVELOPMENT_LOGIN" to "1", "DEMO_LOGIN" to "1")

private fun loginHarness(store: AuthStore?, env: Map<String, String> = emptyMap(), clock: (() -> Instant)? = null, demoCreated: (() -> Unit)? = null) =
    AuthHarness(store, env = loginsOn + env, clock = clock, demoCreated = demoCreated)

/** The value part of the only Set-Cookie of response named name (up to its first ";"). */
private fun cookieOf(response: Response, name: String): String {
    val found = setCookies(response, name)
    assertEquals(1, found.size, "Set-Cookie $name = $found (all: ${allSetCookies(response)})")
    return found[0].removePrefix("$name=").substringBefore(';')
}

/** What both logins answer: the user, the signed token cookie of the session made, and the cache. */
private fun expectLoggedIn(response: Response, store: UserStore, body: String) {
    assertEquals(200, response.status, response.text())
    assertEquals(body, response.text())
    assertEquals("application/json", response.header("Content-Type"))
    assertEquals(1, store.made.size)
    val row = store.made[0]
    assertEquals(listOf("$tokenCookie=${Sessions.sign(row.token, testSecret)}; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax"), setCookies(response, tokenCookie))
    val cached = setCookies(response, dataCookie)
    assertTrue(cached.size == 1 && cached[0].contains("; Max-Age=300; Path=/; HttpOnly; SameSite=Lax"), "session_data = $cached")
    val payload = assertNotNull(CookieCache.decode(cookieOf(response, dataCookie), testSecret, authNow))
    assertEquals(row.token, payload.session.token)
    assertEquals(row.userId, payload.user.id)
    assertEquals(authNow.toEpochMilli(), payload.updatedAt)
    assertEquals(emptyList(), setCookies(response, dontCookie))
}

class AuthLoginTest {
    // The same checks as formCsrfMiddleware (validateFormCsrf of origin-check.mjs) for both logins.
    @Test
    fun `logins refuse what formCsrf refuses`() {
        class Case(val headers: Map<String, String?>, val status: Int, val body: String)
        val evil = "https://evil.example"
        val cases = mapOf(
            "cross-site navigation" to Case(mapOf("Sec-Fetch-Site" to "cross-site", "Sec-Fetch-Mode" to "navigate"), 403, CROSS_SITE),
            // Fetch metadata of a cross-site fetch that is not a navigation: the origin is looked at, which is not ours.
            "cross-site fetch" to Case(mapOf("Sec-Fetch-Site" to "cross-site", "Sec-Fetch-Mode" to "cors", "Origin" to evil), 403, INVALID),
            "fetch metadata without an origin" to Case(mapOf("Origin" to null, "Sec-Fetch-Mode" to "cors"), 403, MISSING),
            "another origin" to Case(mapOf("Origin" to evil), 403, INVALID),
            "another referer" to Case(mapOf("Origin" to null, "Referer" to "$evil/x"), 403, INVALID),
            "a cookie and another origin" to Case(mapOf("Origin" to evil, "Cookie" to "x=y"), 403, INVALID),
            "a cookie and no origin" to Case(mapOf("Origin" to null, "Cookie" to "x=y"), 403, MISSING),
        )
        for (path in listOf("sign-in/local", "sign-in/demo")) {
            for ((name, c) in cases) {
                val store = UserStore()
                val response = loginHarness(store).request("POST", path, headers = c.headers)
                assertEquals(c.status to c.body, response.status to response.text(), "$path $name")
                assertEquals("application/json", response.header("Content-Type"), "$path $name")
                assertTrue(store.made.isEmpty() && store.users.isEmpty() && allSetCookies(response).isEmpty(), "$path $name: made ${store.made}, users ${store.users}")
            }
        }
    }

    // A request with nothing to judge it by (curl) goes through, as validateFormCsrf lets it; so does a same-site navigation.
    @Test
    fun `logins answer requests without browser headers`() {
        for (headers in listOf(
            mapOf("Origin" to null),
            mapOf("Sec-Fetch-Site" to "same-origin", "Sec-Fetch-Mode" to "navigate"),
            mapOf("Sec-Fetch-Site" to "cross-site", "Sec-Fetch-Mode" to "cors"),
        )) {
            val response = loginHarness(UserStore()).request("POST", "sign-in/demo", headers = headers)
            assertEquals(200, response.status, "$headers: ${response.text()}")
        }
    }

    @Test
    fun `logins keep to the settings`() {
        // Off: pathAllowed answers 404 before the handler.
        for (path in listOf("sign-in/local", "sign-in/demo")) {
            val response = AuthHarness(UserStore()).request("POST", path)
            assertEquals(404, response.status, path)
            assertEquals("{\"error\":\"notFound\"}\n", response.text(), path)
        }
        // Without the secret Better Auth does not start.
        val noSecret = loginHarness(UserStore(), mapOf("BETTER_AUTH_SECRET" to "")).request("POST", "sign-in/demo")
        assertEquals(500 to "", noSecret.status to noSecret.text())
        // GET is no login.
        assertEquals(404, loginHarness(UserStore()).request("GET", "sign-in/demo").status)
    }

    @Test
    fun `the local login signs in as github 0`() {
        val store = UserStore()
        val h = loginHarness(store)
        val response = h.request("POST", "sign-in/local", headers = mapOf("User-Agent" to "Mozilla/5.0", "X-Forwarded-For" to "203.0.113.9"))
        expectLoggedIn(response, store, LOCAL_ANSWER)
        val user = store.users.getValue("github:0")
        assertEquals(UserRow("github:0", "ローカル練習用", "github:0@users.invalid", true, "", authNow, authNow), user)
        assertEquals(authNow.plus(Duration.ofDays(30)), store.made[0].expiresAt)
        assertEquals("203.0.113.9", store.made[0].ipAddress)
        assertEquals("Mozilla/5.0", store.made[0].userAgent)
        // The second login finds the user.
        h.request("POST", "sign-in/local")
        assertEquals(1, store.creates)
        assertEquals(2, store.made.size)
        assertEquals("", store.made[1].ipAddress)
    }

    // typle-r's NODE_ENV in development and test records 127.0.0.1 when no address can be trusted (getIP).
    @Test
    fun `a login in development records localhost without a trusted address`() {
        for ((env, want) in mapOf("development" to "127.0.0.1", "dev" to "127.0.0.1", "test" to "127.0.0.1", "" to "", "production" to "")) {
            val store = UserStore()
            loginHarness(store, mapOf("NODE_ENV" to env)).request("POST", "sign-in/demo", headers = mapOf("X-Forwarded-For" to "1.1.1.1, 2.2.2.2"))
            assertEquals(want, store.made[0].ipAddress, "NODE_ENV=$env")
        }
    }

    @Test
    fun `the demo login makes the user once and a two-day session`() {
        val store = UserStore()
        var created = 0
        val h = loginHarness(store, demoCreated = {
            created++
            assertTrue("demo:shared" in store.users, "demoCreated was called before the user was made")
        })
        h.request("POST", "sign-in/demo")
        assertEquals(1 to 1, created to store.creates)
        assertEquals(UserRow("demo:shared", "デモアカウント", "demo:shared@users.invalid", true, "", authNow, authNow), store.users["demo:shared"])
        assertEquals(authNow.plus(Duration.ofHours(48)), store.made[0].expiresAt)
        h.request("POST", "sign-in/demo")
        assertEquals(Triple(1, 1, 2), Triple(created, store.creates, store.made.size))
    }

    // Without the callback the demo login still works.
    @Test
    fun `the demo login without a reset hook`() {
        val response = loginHarness(UserStore()).request("POST", "sign-in/demo")
        assertEquals(200, response.status, response.text())
    }

    @Test
    fun `the demo login answers the user`() {
        val store = UserStore()
        expectLoggedIn(loginHarness(store).request("POST", "sign-in/demo"), store, DEMO_ANSWER)
    }

    // A browser that was not to remember (dont_remember) gets a cookie of its own session, and the cache with it, as
    // setSessionCookie does.
    @Test
    fun `a dont_remember browser keeps its session cookie`() {
        val store = UserStore()
        val h = loginHarness(store, clock = { authNow })
        val response = h.request("POST", "sign-in/local", mapOf(dontCookie to Sessions.sign("true", testSecret)))
        val row = store.made[0]
        assertEquals(listOf("$tokenCookie=${Sessions.sign(row.token, testSecret)}; Path=/; HttpOnly; SameSite=Lax"), setCookies(response, tokenCookie))
        assertEquals(listOf("$dontCookie=${Sessions.sign("true", testSecret)}; Path=/; HttpOnly; SameSite=Lax"), setCookies(response, dontCookie))
        val data = setCookies(response, dataCookie)
        assertTrue(data.size == 1 && !data[0].contains("Max-Age"), "session_data = $data")
        // The cache lasts 60 s here, not the 300 of a browser that remembers.
        val value = cookieOf(response, dataCookie)
        assertNotNull(CookieCache.decode(value, testSecret, authNow.plusSeconds(59)), "cache ended early")
        assertNull(CookieCache.decode(value, testSecret, authNow.plusSeconds(61)), "cache lasted past 60 s")
        // Set-Cookie order of setSessionCookie: the token, dont_remember, then the cache.
        assertEquals(listOf(tokenCookie, dontCookie, dataCookie), allSetCookies(response).map { it.substringBefore('=') })
        // A dont_remember cookie that does not check out is none.
        val forged = loginHarness(UserStore()).request("POST", "sign-in/local", mapOf(dontCookie to "true.forged"))
        assertTrue(setCookies(forged, dontCookie).isEmpty() && setCookies(forged, tokenCookie)[0].contains("Max-Age=2592000"), "${allSetCookies(forged)}")
    }

    // Better Auth's setCookieCache removes the parts of an older session_data cookie the request had (store.chunk()); Go
    // leaves them.
    @Test
    fun `a login removes the parts of an older session_data cookie`() {
        val h = loginHarness(UserStore())
        val response = h.request("POST", "sign-in/local", mapOf("$dataCookie.0" to "a", "$dataCookie.1" to "b"))
        val cookies = allSetCookies(response).map { it.substringBefore('=') }
        assertEquals(listOf(tokenCookie, "$dataCookie.0", "$dataCookie.1", dataCookie), cookies)
        expectRemoved(response, "$dataCookie.0")
        expectRemoved(response, "$dataCookie.1")
    }

    @Test
    fun `logins answer 500 when the database fails`() {
        val boom = RuntimeException("down")
        val breaks = mapOf<String, (UserStore) -> Unit>(
            "find user" to { it.findUserError = boom },
            "create user" to { it.createUserError = boom },
            "create session" to { it.createError = boom },
        )
        for ((name, change) in breaks) {
            val store = UserStore().also(change)
            val h = loginHarness(store)
            val response = h.request("POST", "sign-in/demo")
            assertEquals(500, response.status, name)
            assertEquals("", response.text(), name)
            assertTrue(allSetCookies(response).isEmpty(), name)
            assertEquals(listOf("auth.sign-in.demo"), h.reports, name)
        }
        // No database at all.
        assertEquals(500, loginHarness(null).request("POST", "sign-in/local").status)
    }

    // A callback that fails fails the login (Better Auth awaits created()), after the user is made and before any session.
    @Test
    fun `the demo login fails when the reset fails`() {
        val store = UserStore()
        val h = loginHarness(store, demoCreated = { throw IllegalStateException("reset") })
        val response = h.request("POST", "sign-in/demo")
        assertEquals(500, response.status)
        assertTrue(store.made.isEmpty() && allSetCookies(response).isEmpty())
        assertEquals(listOf("auth.sign-in.demo"), h.reports)
    }

    // Two first logins at once: the one whose insert loses finds the user the other made, and does not reset again.
    @Test
    fun `the demo login losing the race to make the user`() {
        val store = object : UserStore() {
            override fun createUser(user: UserRow): UserRow {
                super.createUser(user) // The other request's insert.
                throw IllegalStateException("duplicate key value violates unique constraint")
            }
        }
        var created = 0
        val response = loginHarness(store, demoCreated = { created++ }).request("POST", "sign-in/demo")
        assertEquals(200, response.status, response.text())
        assertEquals(0, created)
        assertEquals(1, store.made.size)
    }

    // A body that is not JSON is the body's 400, before the origin and the endpoint (authPost).
    @Test
    fun `logins read their body first`() {
        val h = loginHarness(UserStore())
        assertEquals(400, h.post("sign-in/demo", "application/json", "{").status)
        assertEquals(415, h.post("sign-in/demo", "text/plain", "x").status)
        assertEquals(200, h.post("sign-in/demo", "application/json", "{}").status)
    }

    // The logins against the database: the rows they make read back through get-session with the cookie they set.
    @Test
    fun `the local login against the database`() {
        val url = System.getenv("TYPLE_TEST_DATABASE_URL")?.ifEmpty { null }
        assumeTrue(url != null, "TYPLE_TEST_DATABASE_URL is not set")
        val db = Database.open(url!!)
        try {
            val store = DatabaseAuthStore(db)
            val existed = store.findUser("github:0") != null
            val h = AuthHarness(store, env = loginsOn, clock = { Instant.now() })
            val response = h.request("POST", "sign-in/local", headers = mapOf("X-Forwarded-For" to "203.0.113.7"))
            assertEquals(200 to LOCAL_ANSWER, response.status to response.text())
            val token = assertNotNull(Sessions.token(java.net.URLDecoder.decode(cookieOf(response, tokenCookie), "UTF-8"), testSecret))
            try {
                val found = assertNotNull(store.findSession(token))
                val user = found.user
                assertEquals(listOf("github:0", "ローカル練習用", "github:0@users.invalid", true, ""), listOf(user.id, user.name, user.email, user.emailVerified, user.image))
                assertEquals("203.0.113.7", found.session.ipAddress)
                assertTrue(Duration.between(Instant.now(), found.session.expiresAt) > Duration.ofDays(29))
                val got = h.request("GET", "get-session", mapOf(tokenCookie to cookieOf(response, tokenCookie)))
                assertTrue(got.status == 200 && got.text().contains("\"id\":\"github:0\""), "get-session = ${got.status} ${got.text()}")
            } finally {
                store.deleteSession(token)
                if (!existed) db.withConnection { it.execute("DELETE FROM typle_auth_users WHERE id = 'github:0'") }
            }
        } finally {
            db.source.close()
        }
    }
}

// server/internal/web/auth_ratelimit_test.go.
class AuthRateLimitTest {
    private fun forwarded(ip: String) = mapOf("X-Forwarded-For" to ip)
    private fun limited(store: UserStore, nodeEnv: String, clock: (() -> Instant)? = null) =
        loginHarness(store, mapOf("NODE_ENV" to nodeEnv), clock)

    // Better Auth's limiter is on only in production, over every /api/auth path.
    @Test
    fun `the rate limit answers 429 in production`() {
        val store = UserStore()
        val h = limited(store, "production")
        for (i in 0 until 3) assertEquals(200, h.request("POST", "sign-in/local", headers = forwarded("203.0.113.1")).status, "request $i")
        val response = h.request("POST", "sign-in/local", headers = forwarded("203.0.113.1"))
        assertEquals(429 to """{"message":"Too many requests. Please try again later."}""", response.status to response.text())
        assertEquals("application/json", response.header("Content-Type"))
        assertEquals("10", response.header("X-Retry-After"))
        assertTrue(response.header("X-Frame-Options") != null, "the 429 lacks the security headers")
        assertEquals("kotlin", response.header("x-typle-backend"))
        assertEquals(3, store.made.size)
        // Another address has its own count, and so has another path.
        assertEquals(200, h.request("POST", "sign-in/local", headers = forwarded("203.0.113.2")).status)
        assertEquals(200, h.request("GET", "get-session", headers = forwarded("203.0.113.1")).status)
    }

    // The limiter runs before the path is judged: a path that is refused with 404 is counted too.
    @Test
    fun `the rate limit counts every auth path`() {
        val h = limited(UserStore(), "production")
        for (i in 0 until 100) assertEquals(404, h.request("GET", "unknown", headers = forwarded("203.0.113.1")).status, "request $i")
        assertEquals(429, h.request("GET", "unknown/", headers = forwarded("203.0.113.1")).status)
    }

    // A chain of addresses, or none, cannot be told apart: they share one bucket per path.
    @Test
    fun `the rate limit shares a bucket without one address`() {
        val h = limited(UserStore(), "production")
        repeat(3) { h.request("POST", "sign-in/local", headers = forwarded("203.0.113.1, 10.0.0.1")) }
        assertEquals(429, h.request("POST", "sign-in/local").status)
    }

    @Test
    fun `the rate limit ends with its window`() {
        var clock = authNow
        val h = limited(UserStore(), "production") { clock }
        repeat(3) { h.request("POST", "sign-in/local", headers = forwarded("203.0.113.1")) }
        assertEquals(429, h.request("POST", "sign-in/local", headers = forwarded("203.0.113.1")).status)
        clock = clock.plusSeconds(10)
        assertEquals(200, h.request("POST", "sign-in/local", headers = forwarded("203.0.113.1")).status)
    }

    @Test
    fun `the rate limit is off outside production`() {
        for (env in listOf("", "development", "test")) {
            val h = limited(UserStore(), env)
            for (i in 0 until 10) assertEquals(200, h.request("POST", "sign-in/local", headers = forwarded("203.0.113.1")).status, "NODE_ENV=$env request $i")
        }
    }

    // The limiter is the backend's, shared by every request: 160 requests from 8 threads, 100 of them within the limit.
    @Test
    fun `the limit holds when requests come from many threads`() {
        val h = limited(UserStore(), "production")
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        val statuses = (0 until 160).map { pool.submit<Int> { h.request("GET", "unknown", headers = forwarded("203.0.113.5")).status } }.map { it.get() }
        pool.shutdown()
        assertEquals(100, statuses.count { it == 404 })
        assertEquals(60, statuses.count { it == 429 })
    }
}
