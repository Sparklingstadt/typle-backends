package typle

import org.junit.jupiter.api.Assumptions.assumeTrue
import typle.auth.SessionRow
import typle.auth.UserRow
import typle.server.AuthStore
import typle.server.Backend
import typle.server.Database
import typle.server.DatabaseAuthStore
import typle.server.LoginSettings
import typle.server.Request
import typle.server.Response
import typle.server.SessionAndUser
import typle.server.Sessions
import typle.server.execute
import java.time.Duration
import java.time.Instant
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// server/internal/web/signout_everywhere_test.go: POST /api/account/signout-everywhere.

private const val SIGN_OUT_EVERYWHERE = "/api/account/signout-everywhere"

/** A database of sessions of several users, that signing out of every device deletes by user. */
class AccountStore : RowStore() {
    var revokeError: Exception? = null
    val revoked = ArrayList<String>()

    fun add(token: String, userId: String, expires: Duration = Duration.ofHours(1)) {
        sessions[token] = SessionAndUser(
            SessionRow(id = "id-$token", token = token, userId = userId, expiresAt = authNow.plus(expires), createdAt = authNow, updatedAt = authNow,
                ipAddress = "", userAgent = ""),
            UserRow(id = userId, name = "Alice", email = "$userId@users.invalid", emailVerified = true, image = null, createdAt = authNow, updatedAt = authNow),
        )
    }

    override fun deleteUserSessions(userId: String) {
        revokeError?.let { throw it }
        revoked += userId
        sessions.values.removeAll { it.session.userId == userId }
    }
}

/** The routes of the account with a store, the login settings of env, and the failures they report. */
class AccountHarness(val store: AuthStore?, base: String = testBase, env: Map<String, String> = emptyMap(),
                     settings: LoginSettings? = LoginSettings.read(mapOf("AUTH_URL" to base, "BETTER_AUTH_SECRET" to testSecret) + env)) {
    val reports = ArrayList<String>()
    val backend = Backend(true, { null }, { settings }, { store }, { authNow }, { _, _, operation -> reports += operation })
    val origin = base

    /** A POST of the app's own origin signed in as token, unless change says otherwise. */
    fun signOut(token: String?, method: String = "POST", change: (MutableMap<String, String?>) -> Unit = {}): Response {
        val headers = linkedMapOf<String, String?>("Origin" to origin)
        if (token != null) headers["Cookie"] = "${tokenCookieName()}=${Sessions.sign(token, testSecret)}"
        change(headers)
        return backend.handle(Request(method, SIGN_OUT_EVERYWHERE, headers.filterValues { it != null }.map { it.key to it.value!! }) { ByteArray(0) })
    }

    private fun tokenCookieName() = Sessions.cookieName(origin.startsWith("https:"))
}

private fun expectError(response: Response, status: Int, key: String) {
    assertEquals(status to "{\"error\":\"$key\"}\n", response.status to response.text())
}

private fun expectPrivate(response: Response) {
    assertEquals("private, no-store", response.header("Cache-Control"))
    assertEquals("Cookie", response.header("Vary"))
}

class SignOutEverywhereTest {
    @Test
    fun `TestSignOutEverywhereDeletesEveryRow`() {
        val store = AccountStore()
        store.add("token", "github:1")
        store.add("other", "github:1") // a second device's session of the same account
        store.add("bystander", "github:2") // another account's, which stays
        val response = AccountHarness(store).signOut("token")
        assertEquals(204, response.status)
        assertEquals(0, response.body?.size ?: 0)
        expectPrivate(response)
        assertEquals(listOf("bystander"), store.sessions.keys.toList())
        assertEquals(
            listOf(
                "better-auth.session_token=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax",
                "better-auth.session_data=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax",
                "typle-sid-relogin=1; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000",
            ),
            allSetCookies(response),
        )
    }

    @Test
    fun `TestSignOutEverywhereOverHTTPSIsSecure`() {
        val store = AccountStore().apply { add("token", "github:1") }
        val response = AccountHarness(store, "https://typle.example").signOut("token")
        assertEquals(204, response.status, response.text())
        assertEquals(
            listOf(
                "__Secure-better-auth.session_token=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=Lax",
                "__Secure-better-auth.session_data=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=Lax",
                "typle-sid-relogin=1; Path=/; HttpOnly; SameSite=Lax; Secure; Max-Age=2592000",
            ),
            allSetCookies(response),
        )
    }

    @Test
    fun `TestSignOutEverywhereRefusals`() {
        fun store() = AccountStore().apply { add("token", "github:1") }

        // No login settings.
        val noLogin = AccountHarness(store(), settings = null)
        expectError(noLogin.signOut("token"), 503, "authUnavailable")

        // Only POST.
        val h = AccountHarness(store())
        for (method in listOf("GET", "HEAD", "PUT", "PATCH", "DELETE", "OPTIONS")) {
            val response = h.signOut("token", method)
            expectError(response, 405, "methodNotAllowed")
            assertEquals("POST", response.header("Allow"))
        }

        // The app's own Origin, not the Referer, and none at all.
        for ((name, change) in mapOf<String, (MutableMap<String, String?>) -> Unit>(
            "no origin" to { it.remove("Origin") },
            "only a referer" to { it.remove("Origin"); it["Referer"] = "$testBase/settings" },
            "another origin" to { it["Origin"] = "https://evil.example" },
        )) {
            val response = h.signOut("token", change = change)
            expectError(response, 403, "forbiddenRequest")
            assertEquals(emptyList(), allSetCookies(response), name)
        }

        // No session cookie, or one that checks out but has no row, even with a cookie cache of it: the row is read.
        expectError(h.signOut(null), 401, "loginRequired")
        val rows = store()
        val withCache = AccountHarness(rows)
        val cached = cookieValueOf(setCookies(
            Backend(true, { null }, { LoginSettings.read(mapOf("AUTH_URL" to testBase, "BETTER_AUTH_SECRET" to testSecret)) }, { rows }, { authNow })
                .handle(Request("GET", "/api/auth/get-session", listOf("cookie" to "$tokenCookie=${Sessions.sign("token", testSecret)}")) { ByteArray(0) }),
            dataCookie,
        )[0])
        rows.sessions.clear()
        val response = withCache.signOut("token") { it["Cookie"] = it["Cookie"] + "; $dataCookie=$cached" }
        expectError(response, 401, "loginRequired")
        assertEquals(emptyList(), allSetCookies(response))

        // An ended session is none either.
        val ended = AccountStore().apply { add("token", "github:1", Duration.ofMinutes(-1)) }
        expectError(AccountHarness(ended).signOut("token"), 401, "loginRequired")
        assertTrue(ended.revoked.isEmpty())

        // The shared demo account stays signed in for the others.
        val demo = AccountStore().apply { add("token", "demo:shared") }
        expectError(AccountHarness(demo, env = mapOf("DEMO_LOGIN" to "1")).signOut("token"), 403, "demoAccount")
        assertTrue(demo.revoked.isEmpty())
        // And without DEMO_LOGIN its session is none.
        expectError(AccountHarness(demo).signOut("token"), 401, "loginRequired")

        // Without a database, or without BETTER_AUTH_SECRET, the session cannot be read.
        expectError(AccountHarness(null).signOut("token"), 503, "databaseUnavailable")
    }

    // A database that cannot delete keeps the cookies, so that the user can try again; the failure is recorded.
    @Test
    fun `TestSignOutEverywhereWhenTheDatabaseFails`() {
        val store = AccountStore().apply { add("token", "github:1"); revokeError = IllegalStateException("down") }
        val h = AccountHarness(store)
        val response = h.signOut("token")
        expectError(response, 503, "databaseUnavailable")
        assertEquals(emptyList(), allSetCookies(response))
        assertEquals(listOf("session.revoke"), h.reports)
    }
}

/** TestSignOutEverywhereDeletesEveryRow of the Go backend against the real tables (TYPLE_TEST_DATABASE_URL). */
class SignOutEverywhereDatabaseTest {
    private val url = System.getenv("TYPLE_TEST_DATABASE_URL")?.ifEmpty { null }

    @Test
    fun `signing out of every device deletes every row of the account in the database`() {
        assumeTrue(url != null, "TYPLE_TEST_DATABASE_URL is not set")
        val db = Database.open(url!!)
        val owner = "kotlin-test:${Random.nextLong(1_000_000_000, 2_000_000_000)}"
        val bystander = "kotlin-test:${Random.nextLong(2_000_000_000, 3_000_000_000)}"
        try {
            val store = DatabaseAuthStore(db)
            for (id in listOf(owner, bystander)) {
                store.createUser(UserRow(id, "Test", "$id@users.invalid", true, "", Instant.EPOCH, Instant.EPOCH))
            }
            val expires = Instant.now().plus(Duration.ofHours(1))
            val mine = store.createSession(owner, expires, "", "")
            val other = store.createSession(owner, expires, "", "") // a second device
            val theirs = store.createSession(bystander, expires, "", "")
            val response = AccountBackend(store).signOut(mine.token)
            assertEquals(204, response.status, response.text())
            expectPrivate(response)
            assertNull(store.findSession(mine.token))
            assertNull(store.findSession(other.token))
            assertNotNull(store.findSession(theirs.token))
            assertEquals(3, allSetCookies(response).size)
        } finally {
            db.withConnection { c ->
                c.execute("DELETE FROM typle_auth_users WHERE id = ANY(?)", c.createArrayOf("text", arrayOf(owner, bystander)))
            }
            db.source.close()
        }
    }
}

/** A harness whose clock is the real one, for sessions made in a real database. */
private class AccountBackend(store: AuthStore) {
    private val backend = Backend(true, { null }, { LoginSettings.read(mapOf("AUTH_URL" to testBase, "BETTER_AUTH_SECRET" to testSecret)) }, { store }, Instant::now)

    fun signOut(token: String): Response = backend.handle(
        Request("POST", SIGN_OUT_EVERYWHERE, listOf("origin" to testBase, "cookie" to "$tokenCookie=${Sessions.sign(token, testSecret)}")) { ByteArray(0) },
    )
}
