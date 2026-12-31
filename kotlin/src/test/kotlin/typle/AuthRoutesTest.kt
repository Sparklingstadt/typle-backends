package typle

import typle.auth.CachePayload
import typle.auth.CookieCache
import typle.auth.SessionRow
import typle.auth.UserRow
import typle.lib.JsObject
import typle.lib.JsonParser
import typle.lib.JsonWriter
import typle.server.Account
import typle.server.AuthStore
import typle.server.Backend
import typle.server.LoginSettings
import typle.server.Request
import typle.server.Response
import typle.server.SessionAndUser
import typle.server.Sessions
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

// server/internal/web/auth_getsession_test.go, auth_signout_test.go and the shared body's tests of auth_social_test.go
// (TestLoginMayOnlyComeBackToThisSite, TestSocialLoginFailures, TestAuthPostsReadTheirBodyAsBetterCallDoes,
// TestLoginsAndSignOutTakeAJSONBody), run against sign-out, plus where Kotlin follows Better Auth 1.7.28 over Go.

/** The clock of the tests of /api/auth. */
val authNow: Instant = Instant.parse("2026-11-28T12:00:00Z")

const val testBase = "http://localhost:3000"
const val testSecret = "test secret"
const val tokenCookie = "better-auth.session_token"
const val dataCookie = "better-auth.session_data"
const val dontCookie = "better-auth.dont_remember"

/** A database of session rows, as AuthStore.findSession and deleteSession answer them. */
open class RowStore : AuthStore {
    val sessions = LinkedHashMap<String, SessionAndUser>()
    var findError: Exception? = null
    var deleteError: Exception? = null
    val deleted = ArrayList<String>()
    var finds = 0

    override fun findSession(token: String): SessionAndUser? {
        finds++
        findError?.let { throw it }
        return sessions[token]
    }

    override fun deleteSession(token: String) {
        deleteError?.let { throw it }
        deleted += token
        sessions.remove(token)
    }

    override fun deleteUserSessions(userId: String): Unit = fail("not used")
    override fun deleteEndedSessions(userId: String, now: Instant): Unit = fail("not used")
    override fun createSession(userId: String, expiresAt: Instant, ip: String, userAgent: String): SessionRow = fail("not used")
    override fun findUser(id: String): UserRow? = fail("not used")
    override fun createUser(user: UserRow): UserRow = fail("not used")
    override fun createVerification(identifier: String, value: String, expiresAt: Instant): Unit = fail("not used")
    override fun findVerification(identifier: String): String? = fail("not used")
    override fun findVerificationUntil(identifier: String, now: Instant): String? = fail("not used")
    override fun deleteVerification(identifier: String): Unit = fail("not used")
    override fun findAccount(providerId: String, accountId: String): String? = fail("not used")
    override fun createAccount(userId: String, providerId: String, accountId: String, scope: String): Unit = fail("not used")
    override fun createOAuthUser(user: UserRow, providerId: String, accountId: String, scope: String): UserRow = fail("not used")
    override fun updateAccountOnSignIn(providerId: String, accountId: String): Unit = fail("not used")
    override fun findUserByEmail(email: String): Boolean = fail("not used")
    override fun updateUserProfile(userId: String, name: String, image: String?): Unit = fail("not used")
}

/** A store with one session of a user named Alice, which ends after expires (from authNow). */
fun rowsOf(token: String, expires: Duration): RowStore = RowStore().apply {
    sessions[token] = SessionAndUser(
        SessionRow(id = "session-id", token = token, userId = "github:1", expiresAt = authNow.plus(expires),
            createdAt = authNow.minus(Duration.ofHours(1)), updatedAt = authNow.minus(Duration.ofHours(1)), ipAddress = "", userAgent = "Mozilla/5.0"),
        UserRow(id = "github:1", name = "Alice", email = "github:1@users.invalid", emailVerified = true, image = null,
            createdAt = authNow.minus(Duration.ofHours(24)), updatedAt = authNow.minus(Duration.ofHours(24))),
    )
}

/** The routes with a store, the login settings of env (AUTH_URL base, BETTER_AUTH_SECRET testSecret) and authNow. */
class AuthHarness(
    store: AuthStore?,
    base: String = testBase,
    env: Map<String, String> = emptyMap(),
    settings: LoginSettings? = LoginSettings.read(mapOf("AUTH_URL" to base, "BETTER_AUTH_SECRET" to testSecret) + env),
    now: Instant = authNow,
    /** The clock, when a test moves it (now is then ignored). */
    clock: (() -> Instant)? = null,
    /** What the demo login calls once, when it makes the demo user. */
    demoCreated: (() -> Unit)? = null,
) {
    val reports = ArrayList<String>()
    val backend = Backend(true, { null }, { settings }, { store }, clock ?: { now }, { _, _, operation -> reports += operation }, demoCreated)

    /**
     * A request to /api/auth/<path> (its query after "?") with these cookies; a POST comes from base's origin. headers
     * are set after (a null value removes a header).
     */
    fun request(method: String, path: String, cookies: Map<String, String>? = null, headers: Map<String, String?> = emptyMap(),
                body: String = "", contentType: String? = null): Response {
        val all = LinkedHashMap<String, String>()
        if (method == "POST") all["Origin"] = testBase
        if (contentType != null) all["Content-Type"] = contentType
        if (!cookies.isNullOrEmpty()) all["Cookie"] = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        for ((name, value) in headers) if (value == null) all.remove(name) else all[name] = value
        val query = path.substringAfter('?', "")
        return backend.handle(Request(method, "/api/auth/" + path.substringBefore('?'), all.toList(), query) { body.toByteArray() })
    }

    /** A POST of body as Content-Type contentType ("" sends none). */
    fun post(path: String, contentType: String, body: String, headers: Map<String, String?> = emptyMap()) =
        request("POST", path, null, headers, body, contentType.ifEmpty { null })
}

fun signedToken(token: String) = linkedMapOf(tokenCookie to Sessions.sign(token, testSecret))

fun setCookies(response: Response, name: String) =
    response.headers.filter { it.first.equals("Set-Cookie", true) && it.second.startsWith("$name=") }.map { it.second }

fun allSetCookies(response: Response) = response.headers.filter { it.first.equals("Set-Cookie", true) }.map { it.second }

fun expectRemoved(response: Response, name: String) {
    val found = setCookies(response, name)
    assertTrue(found.isNotEmpty() && found.last().startsWith("$name=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"),
        "Set-Cookie $name = $found (all: ${allSetCookies(response)})")
}

fun expectNoStore(response: Response) {
    assertEquals("no-store", response.header("Cache-Control"))
    assertEquals("no-cache", response.header("Pragma"))
    assertEquals("application/json", response.header("Content-Type"))
}

fun expectAuthError(response: Response, status: Int, body: String) {
    assertEquals(status to body, response.status to response.text())
    assertEquals("application/json", response.header("Content-Type"))
}

fun answerOf(response: Response): JsObject {
    assertEquals(200, response.status, response.text())
    return JsonParser.parse(response.text()) as JsObject
}

@Suppress("UNCHECKED_CAST")
fun JsObject.at(vararg path: String): Any? = path.fold(this as Any?) { v, k -> (v as JsObject)[k] }

/** The value a Set-Cookie value sets. */
fun cookieValueOf(setCookie: String) = setCookie.substringAfter('=').substringBefore(';')

class GetSessionTest {
    @Test
    fun `TestGetSessionWithoutCookieIsNull`() {
        val h = AuthHarness(rowsOf("token", Duration.ofHours(1)))
        val response = h.request("GET", "get-session")
        assertEquals(200 to "null", response.status to response.text())
        expectNoStore(response)
        assertEquals(emptyList(), allSetCookies(response))
        // A cookie whose signature does not check out is none.
        val forged = h.request("GET", "get-session", mapOf(tokenCookie to Sessions.sign("token", "another secret")))
        assertEquals("null", forged.text())
        assertEquals(emptyList(), allSetCookies(forged))
        // Only GET answers.
        assertEquals(404, h.request("POST", "get-session").status)
    }

    @Test
    fun `TestGetSessionReadsTheRowAndSetsTheCache`() {
        val h = AuthHarness(rowsOf("token", Duration.ofHours(1)))
        val response = h.request("GET", "get-session", signedToken("token"))
        val answer = answerOf(response)
        assertEquals("github:1", answer.at("user", "id"))
        assertEquals("2026-11-28T13:00:00.000Z", answer.at("session", "expiresAt"))
        // The members are in the order the adapter gives them.
        assertEquals("""{"session":{"expiresAt":"2026-11-28T13:00:00.000Z","token":"token","createdAt":"2026-11-28T11:00:00.000Z",""" +
            """"updatedAt":"2026-11-28T11:00:00.000Z","ipAddress":"","userAgent":"Mozilla/5.0","userId":"github:1","id":"session-id"},""" +
            """"user":{"name":"Alice","email":"github:1@users.invalid","emailVerified":true,"image":null,""" +
            """"createdAt":"2026-11-27T12:00:00.000Z","updatedAt":"2026-11-27T12:00:00.000Z","id":"github:1"}}""", response.text())
        expectNoStore(response)
        val cached = setCookies(response, dataCookie)
        assertEquals(1, cached.size, "$cached")
        assertTrue(cached[0].endsWith("; Max-Age=300; Path=/; HttpOnly; SameSite=Lax"), cached[0])
        val payload = assertNotNull(CookieCache.decode(cookieValueOf(cached[0]), testSecret, authNow))
        assertEquals("token" to "github:1", payload.session.token to payload.user.id)
        // The session is not extended: no session_token is set.
        assertEquals(emptyList(), setCookies(response, tokenCookie))
    }

    @Test
    fun `TestGetSessionIsServedFromTheCache`() {
        val rows = rowsOf("token", Duration.ofHours(1))
        val h = AuthHarness(rows)
        val cached = cookieValueOf(setCookies(h.request("GET", "get-session", signedToken("token")), dataCookie)[0])

        rows.sessions.remove("token")
        val response = h.request("GET", "get-session", signedToken("token") + (dataCookie to cached))
        val answer = answerOf(response)
        assertEquals("github:1" to "token", answer.at("user", "id") to answer.at("session", "token"))
        assertEquals(emptyList(), allSetCookies(response))
        expectNoStore(response)

        // Without the row and without the cache, the session is gone.
        assertEquals("null", h.request("GET", "get-session", signedToken("token")).text())
        // The cache of another session is not used: it is removed and the row is read.
        val mismatch = h.request("GET", "get-session", signedToken("another") + (dataCookie to cached))
        assertEquals("null", mismatch.text())
        expectRemoved(mismatch, dataCookie)
        // disableCookieCache reads the row (getSessionQuerySchema's z.coerce.boolean: any text but "" is true).
        assertEquals("null", h.request("GET", "get-session?disableCookieCache=false", signedToken("token") + (dataCookie to cached)).text())
        assertEquals("token", answerOf(h.request("GET", "get-session?disableCookieCache=", signedToken("token") + (dataCookie to cached))).at("session", "token"))
    }

    @Test
    fun `TestGetSessionOfAnExpiredRowIsNullAndRemovesIt`() {
        val rows = rowsOf("token", Duration.ofMinutes(-1))
        val h = AuthHarness(rows)
        val response = h.request("GET", "get-session", signedToken("token"))
        assertEquals(200 to "null", response.status to response.text())
        expectNoStore(response)
        expectRemoved(response, tokenCookie)
        expectRemoved(response, dataCookie)
        expectRemoved(response, dontCookie)
        assertEquals(listOf("token"), rows.deleted)
        assertTrue(rows.sessions.isEmpty())
        // A row that is not there is removed from the cookies only.
        val unknown = h.request("GET", "get-session", signedToken("nobody"))
        assertEquals("null", unknown.text())
        expectRemoved(unknown, tokenCookie)
        assertEquals(1, rows.deleted.size)
    }

    @Test
    fun `TestGetSessionWithATamperedCacheReadsTheRow`() {
        val h = AuthHarness(rowsOf("token", Duration.ofHours(1)))
        val response = h.request("GET", "get-session", signedToken("token") + (dataCookie to "eyJzZXNzaW9uIjp7fSwiZXhwaXJlc0F0IjoxLCJzaWduYXR1cmUiOiJ4In0"))
        assertEquals("Alice", answerOf(response).at("user", "name"))
        // The cache that does not check out is removed, and the row's replaces it.
        val found = setCookies(response, dataCookie)
        assertEquals(2, found.size, "$found")
        assertTrue(found[0].startsWith("$dataCookie=; Max-Age=0;") && found[1].contains("Max-Age=300"), "$found")
    }

    @Test
    fun `TestGetSessionRememberingNothingSetsNoCache`() {
        val h = AuthHarness(rowsOf("token", Duration.ofHours(1)))
        val response = h.request("GET", "get-session", signedToken("token") + (dontCookie to Sessions.sign("true", testSecret)))
        assertEquals("github:1", answerOf(response).at("user", "id"))
        assertEquals(emptyList(), setCookies(response, dataCookie))
        // disableRefresh answers from the row without a new cache.
        val fresh = h.request("GET", "get-session?disableRefresh=true", signedToken("token"))
        answerOf(fresh)
        assertEquals(emptyList(), setCookies(fresh, dataCookie))
    }

    @Test
    fun `TestGetSessionWhenTheDatabaseIsDown`() {
        val rows = rowsOf("token", Duration.ofHours(1))
        rows.findError = IllegalStateException("down")
        val h = AuthHarness(rows)
        val response = h.request("GET", "get-session", signedToken("token"))
        expectAuthError(response, 500, """{"message":"Failed to get session","code":"FAILED_TO_GET_SESSION"}""")
        expectNoStore(response)
        assertEquals(emptyList(), allSetCookies(response))
        assertEquals(listOf("auth.get-session"), h.reports)
        // Without a database the row cannot be read either.
        val none = AuthHarness(null)
        expectAuthError(none.request("GET", "get-session", signedToken("token")), 500, """{"message":"Failed to get session","code":"FAILED_TO_GET_SESSION"}""")
        assertEquals(listOf("auth.get-session"), none.reports)
    }

    // Better Auth's get-session does not refuse the demo account; only the data's routes do (signedIn).
    // The Sparklingstadt ID login was removed in typle-r v2.72.0; a session made with it before is read until it ends.
    @Test
    fun `TestGetSessionOfASidAccountStillAnswers`() {
        val rows = rowsOf("token", Duration.ofHours(1))
        val found = rows.sessions.getValue("token")
        rows.sessions["token"] = SessionAndUser(found.session.copy(userId = "sid:abc123"), found.user.copy(id = "sid:abc123", email = "sid:abc123@users.invalid"))
        val response = AuthHarness(rows).request("GET", "get-session", signedToken("token"))
        assertEquals(200 to "sid:abc123", response.status to answerOf(response).at("user", "id"))
    }

    @Test
    fun `TestGetSessionAnswersTheDemoAccountWithoutDemoLogin`() {
        val rows = rowsOf("token", Duration.ofHours(1))
        val found = rows.sessions["token"]!!
        rows.sessions["token"] = found.copy(user = found.user.copy(id = Account.DEMO_ACCOUNT_ID))
        assertEquals(Account.DEMO_ACCOUNT_ID, answerOf(AuthHarness(rows).request("GET", "get-session", signedToken("token"))).at("user", "id"))
    }

    @Test
    fun `TestGetSessionOverHTTPSUsesTheSecureCookies`() {
        val h = AuthHarness(rowsOf("token", Duration.ofHours(1)), base = "https://typle.example")
        val response = h.request("GET", "get-session", mapOf("__Secure-better-auth.session_token" to Sessions.sign("token", testSecret)))
        answerOf(response)
        val found = setCookies(response, "__Secure-better-auth.session_data")
        assertEquals(1, found.size)
        assertTrue(found[0].endsWith("; Max-Age=300; Path=/; HttpOnly; Secure; SameSite=Lax"), found[0])
    }

    // Where Kotlin follows Better Auth 1.7.28 over the Go port.

    @Test
    fun `a session_data that is not base64 fails get-session with 500, as getSession's catch answers decodeCookieCache's throw`() {
        val rows = rowsOf("token", Duration.ofHours(1))
        val h = AuthHarness(rows)
        val response = h.request("GET", "get-session", signedToken("token") + (dataCookie to "!!!"))
        expectAuthError(response, 500, """{"message":"Failed to get session","code":"FAILED_TO_GET_SESSION"}""")
        expectNoStore(response)
        assertEquals(emptyList(), allSetCookies(response))
        assertEquals(0, rows.finds)
        assertEquals(listOf("auth.get-session"), h.reports)
        // Not with disableCookieCache, which does not decode it; nor without a signed session_token.
        assertEquals("Alice", answerOf(h.request("GET", "get-session?disableCookieCache=1", signedToken("token") + (dataCookie to "!!!"))).at("user", "name"))
        assertEquals("null", h.request("GET", "get-session", mapOf(dataCookie to "!!!")).text())
    }

    @Test
    fun `a session_data split into chunks answers, and writing the cache or removing it expires the chunks`() {
        val rows = rowsOf("token", Duration.ofHours(1))
        val h = AuthHarness(rows)
        val value = cookieValueOf(setCookies(h.request("GET", "get-session", signedToken("token")), dataCookie)[0])
        rows.sessions.remove("token")
        val chunks = signedToken("token") + ("$dataCookie.1" to value.substring(50)) + ("$dataCookie.0" to value.substring(0, 50))
        val cached = h.request("GET", "get-session", chunks)
        assertEquals("token", answerOf(cached).at("session", "token"))
        assertEquals(emptyList(), allSetCookies(cached))

        // A cache that is not read (another session's) is removed, then the row is read; setCookieCache's store.chunk()
        // expires the chunks the request had, in its order, and sets the whole value after them.
        val other = rowsOf("other", Duration.ofHours(1))
        val o = AuthHarness(other)
        val refreshed = o.request("GET", "get-session", signedToken("other") + ("$dataCookie.1" to value.substring(50)) + ("$dataCookie.0" to value.substring(0, 50)))
        assertEquals("other", answerOf(refreshed).at("session", "token"))
        val set = allSetCookies(refreshed)
        assertEquals(4, set.size, "$set")
        assertTrue(set[0].startsWith("$dataCookie=; Max-Age=0;"), set[0])
        assertTrue(set[1].startsWith("$dataCookie.1=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"), set[1])
        assertTrue(set[2].startsWith("$dataCookie.0=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"), set[2])
        assertTrue(set[3].startsWith("$dataCookie=ey") && set[3].endsWith("; Max-Age=300; Path=/; HttpOnly; SameSite=Lax"), set[3])

        // deleteSessionCookie: the session_data entries set so far go, then each part the request had is removed too.
        val ended = h.request("GET", "get-session", signedToken("nobody") + ("$dataCookie.0" to "x") + (dataCookie to "y"))
        assertEquals("null", ended.text())
        assertEquals(listOf(
            "$tokenCookie=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
            "$dataCookie=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
            "$dataCookie.0=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
            "$dataCookie=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
            "$dontCookie=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
        ), allSetCookies(ended))
    }

    @Test
    fun `a repeated query flag is an array, which z_coerce_boolean reads as true`() {
        val h = AuthHarness(rowsOf("token", Duration.ofHours(1)))
        for (query in listOf("disableRefresh=&disableRefresh=", "disableRefresh=x&disableRefresh=", "disableRefresh=+")) {
            val response = h.request("GET", "get-session?$query", signedToken("token"))
            answerOf(response)
            assertEquals(emptyList(), setCookies(response, dataCookie), query)
        }
        assertEquals(1, setCookies(h.request("GET", "get-session?disableRefresh=", signedToken("token")), dataCookie).size)
    }

    @Test
    fun `without the login settings or the secret, Better Auth does not start, 500 without a body`() {
        // AUTH_URL that is no http(s) URL (readLoginSettings is null): the allowed paths are 500, the others 404 as before.
        val noUrl = AuthHarness(rowsOf("token", Duration.ofHours(1)), settings = null)
        for ((method, path) in listOf("GET" to "get-session", "POST" to "sign-out")) {
            val response = noUrl.request(method, path, signedToken("token"))
            assertEquals(500 to "", response.status to response.text(), "$method $path")
            assertEquals(emptyList(), allSetCookies(response))
        }
        assertEquals(404, noUrl.request("POST", "sign-in/demo").status)
        assertEquals(listOf("auth.start", "auth.start"), noUrl.reports)
        val noSecret = AuthHarness(rowsOf("token", Duration.ofHours(1)), env = mapOf("BETTER_AUTH_SECRET" to " "))
        val response = noSecret.request("POST", "sign-out", signedToken("token"))
        assertEquals(500 to "", response.status to response.text())
        assertEquals(listOf("auth.start"), noSecret.reports)
    }
}

class SignOutTest {
    @Test
    fun `TestSignOutDeletesTheRowAndTheCookies`() {
        val rows = rowsOf("token", Duration.ofHours(1))
        val response = AuthHarness(rows).request("POST", "sign-out", signedToken("token"))
        expectAuthError(response, 200, """{"success":true}""")
        assertEquals(listOf("token"), rows.deleted)
        expectRemoved(response, tokenCookie)
        expectRemoved(response, dataCookie)
        expectRemoved(response, dontCookie)
        // The relogin cookie of the Sparklingstadt ID login went with it (typle-r v2.72.0).
        assertEquals(emptyList(), setCookies(response, "typle-sid-relogin"))
    }

    @Test
    fun `TestSignOutFromAnotherOriginIsRefused`() {
        for ((name, change) in mapOf(
            "another origin" to mapOf("Origin" to "https://evil.example"),
            "another port" to mapOf("Origin" to "http://localhost:3001"),
            "another referer" to mapOf("Origin" to null, "Referer" to "https://evil.example/x"),
            "a path, not an origin" to mapOf("Origin" to "/signin"),
            "userinfo before another host" to mapOf("Origin" to "http://localhost:3000@evil.example"),
            "a backslash before another host" to mapOf("Origin" to "http://evil.example\\@localhost:3000"),
        )) {
            val rows = rowsOf("token", Duration.ofHours(1))
            val response = AuthHarness(rows).request("POST", "sign-out", signedToken("token"), change)
            expectAuthError(response, 403, """{"message":"Invalid origin","code":"INVALID_ORIGIN"}""")
            assertTrue(rows.deleted.isEmpty() && rows.sessions.size == 1 && allSetCookies(response).isEmpty(), name)
        }
    }

    // Better Auth reads the Referer when there is no Origin, and checks neither without a Cookie header.
    @Test
    fun `TestSignOutOriginRules`() {
        var h = AuthHarness(rowsOf("token", Duration.ofHours(1)))
        val missing = """{"message":"Missing or null Origin","code":"MISSING_OR_NULL_ORIGIN"}"""
        expectAuthError(h.request("POST", "sign-out", signedToken("token"), mapOf("Origin" to null)), 403, missing)
        expectAuthError(h.request("POST", "sign-out", signedToken("token"), mapOf("Origin" to "null")), 403, missing)
        assertEquals(200, h.request("POST", "sign-out", signedToken("token"), mapOf("Origin" to null, "Referer" to "$testBase/settings?x=1")).status)
        // An Origin of the same site written otherwise (case, default port) is the same origin.
        h = AuthHarness(rowsOf("token", Duration.ofHours(1)))
        assertEquals(200, h.request("POST", "sign-out", signedToken("token"), mapOf("Origin" to "HTTP://LOCALHOST:3000")).status)
        h = AuthHarness(rowsOf("token", Duration.ofHours(1)), base = "http://localhost")
        assertEquals(200, h.request("POST", "sign-out", signedToken("token"), mapOf("Origin" to "http://localhost:80")).status)
        // "null" from a same-origin page is the request's own origin (Sec-Fetch-Site), which is the app's here.
        h = AuthHarness(rowsOf("token", Duration.ofHours(1)))
        val inferred = h.request("POST", "sign-out", signedToken("token"),
            mapOf("Origin" to "null", "Sec-Fetch-Site" to "same-origin", "Host" to "localhost:3000"))
        assertEquals(200, inferred.status, inferred.text())
        // Of another host it is that host's origin.
        h = AuthHarness(rowsOf("token", Duration.ofHours(1)))
        expectAuthError(h.request("POST", "sign-out", signedToken("token"),
            mapOf("Origin" to "null", "Sec-Fetch-Site" to "same-origin", "Host" to "evil.example")), 403, """{"message":"Invalid origin","code":"INVALID_ORIGIN"}""")
    }

    @Test
    fun `TestSignOutWithoutASessionStillAnswers`() {
        val rows = rowsOf("token", Duration.ofHours(1))
        val h = AuthHarness(rows)
        // No Cookie header: no origin is looked at.
        val response = h.request("POST", "sign-out", null, mapOf("Origin" to null))
        expectAuthError(response, 200, """{"success":true}""")
        expectRemoved(response, tokenCookie)
        assertTrue(rows.deleted.isEmpty())
        // A cookie that does not check out deletes nothing.
        assertEquals(200, h.request("POST", "sign-out", mapOf(tokenCookie to "token.xxxx")).status)
        assertTrue(rows.deleted.isEmpty())
    }

    // A database that cannot delete the row does not stop the sign-out: the cookies go, and the failure is recorded.
    @Test
    fun `TestSignOutGoesOnWhenTheDatabaseFails`() {
        val rows = rowsOf("token", Duration.ofHours(1))
        rows.deleteError = IllegalStateException("down")
        val h = AuthHarness(rows)
        val response = h.request("POST", "sign-out", signedToken("token"))
        expectAuthError(response, 200, """{"success":true}""")
        expectRemoved(response, tokenCookie)
        assertEquals(listOf("auth.sign-out"), h.reports)
    }

    @Test
    fun `TestSignOutOverHTTPSRemovesTheSecureCookies`() {
        val h = AuthHarness(rowsOf("token", Duration.ofHours(1)), base = "https://typle.example")
        val response = h.request("POST", "sign-out", null, mapOf("Origin" to "https://typle.example"))
        assertEquals(listOf("__Secure-$tokenCookie=; Max-Age=0; Path=/; HttpOnly; Secure; SameSite=Lax"), setCookies(response, "__Secure-$tokenCookie"))
    }

    @Test
    fun `sign-out removes the chunks of session_data the request had (deleteSessionCookie's clean)`() {
        val rows = rowsOf("token", Duration.ofHours(1))
        val response = AuthHarness(rows).request("POST", "sign-out", signedToken("token") + ("$dataCookie.0" to "a") + ("$dataCookie.1" to "b"))
        assertEquals(listOf(
            "$tokenCookie=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
            "$dataCookie=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
            "$dataCookie.0=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
            "$dataCookie.1=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
            "$dontCookie=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
        ), allSetCookies(response))
    }
}

/** better-call's getBody and originCheckMiddleware, as every /api/auth POST reads its body; checked with sign-out. */
class AuthBodyTest {
    private val malformed = """{"message":"Invalid JSON in request body","code":"BAD_REQUEST"}"""
    private val untrusted = """{"message":"Invalid callbackURL","code":"INVALID_CALLBACK_URL"}"""

    /** A sign-out with this body and Content-Type, of a signed session_token: a refusal deletes nothing and sets nothing. */
    private fun signOut(contentType: String, body: String, query: String = "", headers: Map<String, String?> = emptyMap()): Pair<Response, RowStore> {
        val rows = rowsOf("token", Duration.ofHours(1))
        val all = LinkedHashMap<String, String?>(mapOf("Cookie" to "$tokenCookie=${Sessions.sign("token", testSecret)}"))
        all.putAll(headers)
        return AuthHarness(rows).post("sign-out$query", contentType, body, all) to rows
    }

    private fun expectRefused(contentType: String, body: String, status: Int, answer: String, query: String = "", headers: Map<String, String?> = emptyMap()) {
        val (response, rows) = signOut(contentType, body, query, headers)
        assertEquals(status to answer, response.status to response.text(), "$contentType $body $query")
        assertEquals("application/json", response.header("Content-Type"))
        assertTrue(rows.deleted.isEmpty() && allSetCookies(response).isEmpty(), "$contentType $body: ${allSetCookies(response)}")
    }

    @Test
    fun `TestAuthPostsReadTheirBodyAsBetterCallDoes (sign-out)`() {
        val notJSON = """{"message":"Content-Type \"application/x-www-form-urlencoded\" is not allowed. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}"""
        val plain = """{"message":"Content-Type \"Text/Plain; charset=utf-8\" is not allowed. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}"""
        val noType = """{"message":"Content-Type is required. Allowed types: application/json","code":"UNSUPPORTED_MEDIA_TYPE"}"""
        expectRefused("application/x-www-form-urlencoded", "provider=github", 415, notJSON)
        expectRefused("Text/Plain; charset=utf-8", "{}", 415, plain)
        expectRefused("", "{}", 415, noType)
        expectRefused("application/json", "{", 400, malformed)
        expectRefused("application/json", "", 400, malformed)
        expectRefused("application/json; charset=utf-8", """{"provider":"github"} x""", 400, malformed)
        expectRefused("application/json", """{"provider":"github","callbackURL":"https://evil.example"}""", 403, untrusted)
        // Without a body and a Content-Type, the body is undefined: the sign-out goes through.
        assertEquals(200, signOut("", "").first.status)
        // A leading byte order mark is dropped, as request.json() decodes the body; a media type of another case is JSON.
        assertEquals(200, signOut("Application/JSON ; charset=utf-8", "﻿{}").first.status)
    }

    @Test
    fun `TestLoginsAndSignOutTakeAJSONBody (sign-out)`() {
        val (response, _) = signOut("application/json", """{"callbackURL":"/"}""")
        expectAuthError(response, 200, """{"success":true}""")
        // sign-out's body schema: an optional object of callbackURL, disableRedirect and state.
        for ((body, message) in mapOf(
            "[]" to "[body] Invalid input: expected object, received array",
            "null" to "[body] Invalid input: expected object, received null",
            "\"x\"" to "[body] Invalid input: expected object, received string",
            "5" to "[body] Invalid input: expected object, received number",
            """{"disableRedirect":"a","state":1}""" to "[body.disableRedirect] Invalid input: expected boolean, received string; [body.state] Invalid input: expected string, received number",
            """{"state":null,"callbackURL":"/","disableRedirect":true}""" to "[body.state] Invalid input: expected string, received null",
            """{"callbackURL":"","state":{}}""" to "[body.state] Invalid input: expected string, received object",
        )) {
            expectRefused("application/json", body, 400, JsonWriter.stringify(JsObject().apply { put("message", message); put("code", "VALIDATION_ERROR") }))
        }
    }

    // originCheckMiddleware: callbackURL (of the body, or else of the query), redirectTo, errorCallbackURL and
    // newUserCallbackURL must be a safe path of this site or a URL at AUTH_URL's origin.
    @Test
    fun `TestLoginMayOnlyComeBackToThisSite (sign-out)`() {
        for ((case, answer) in listOf(
            ("""{"callbackURL":"https://evil.example/"}""" to "") to (403 to untrusted),
            ("""{"callbackURL":"//evil.example"}""" to "") to (403 to untrusted),
            ("""{"callbackURL":"/\\evil.example"}""" to "") to (403 to untrusted),
            ("""{"callbackURL":"/%2F/evil.example"}""" to "") to (403 to untrusted),
            ("""{"callbackURL":"/a%5cb"}""" to "") to (403 to untrusted),
            ("""{"callbackURL":"/a\tb"}""" to "") to (403 to untrusted),
            ("""{"callbackURL":"javascript:alert(1)"}""" to "") to (403 to untrusted),
            ("""{"callbackURL":"http:evil.example"}""" to "") to (403 to untrusted),
            // U+1806 or a joiner in the trusted host: IDNA2003 would drop them, Node does not; refused.
            ("""{"callbackURL":"http://local\u1806host:3000/x"}""" to "") to (403 to untrusted),
            ("""{"callbackURL":"http://local\u200dhost:3000/x"}""" to "") to (403 to untrusted),
            ("""{}""" to "?callbackURL=https%3A%2F%2Fevil.example") to (403 to untrusted),
            ("""{"errorCallbackURL":"https://evil.example"}""" to "") to (403 to """{"message":"Invalid errorCallbackURL","code":"INVALID_ERROR_CALLBACK_URL"}"""),
            ("""{"newUserCallbackURL":"https://evil.example"}""" to "") to (403 to """{"message":"Invalid newUserCallbackURL","code":"INVALID_NEW_USER_CALLBACK_URL"}"""),
            ("""{"redirectTo":"https://evil.example"}""" to "") to (403 to """{"message":"Invalid redirectURL","code":"INVALID_REDIRECT_URL"}"""),
            ("""{"callbackURL":5}""" to "") to (400 to """{"message":"Invalid callbackURL: expected a string"}"""),
            ("""{"redirectTo":true}""" to "") to (400 to """{"message":"Invalid redirectURL: expected a string"}"""),
            ("""{}""" to "?callbackURL=/a&callbackURL=/b") to (400 to """{"message":"Invalid callbackURL: expected a string"}"""),
            // The first that fails is answered: callbackURL before errorCallbackURL.
            ("""{"errorCallbackURL":"https://evil.example","callbackURL":"https://evil.example"}""" to "") to (403 to untrusted),
            // The URLs are looked at before the body's schema.
            ("""{"callbackURL":"https://evil.example","state":1}""" to "") to (403 to untrusted),
        )) {
            expectRefused("application/json", case.first, answer.first, answer.second, case.second)
        }
        for (back in listOf("/play", "$testBase/play", "http://LOCALHOST:3000/x", "/play?x=//evil.example#y", " http://localhost:3000/", "http:/\\localhost:3000")) {
            val body = JsonWriter.stringify(JsObject().apply { put("callbackURL", back); put("errorCallbackURL", "/signin") })
            assertEquals(200, signOut("application/json", body).first.status, back)
        }
        // A falsy callbackURL of the body is not looked at, and then the query's is.
        assertEquals(200, signOut("application/json", """{"callbackURL":"","redirectTo":0,"errorCallbackURL":null}""").first.status)
        expectRefused("application/json", """{"callbackURL":false}""", 403, untrusted, "?callbackURL=https://evil.example")
        assertEquals(200, signOut("application/json", """{"callbackURL":"/ok"}""", "?callbackURL=https://evil.example").first.status)
    }

    @Test
    fun `TestSocialLoginFailures (sign-out), the body is read before the origin is checked`() {
        expectRefused("application/json", "{}", 403, """{"message":"Invalid origin","code":"INVALID_ORIGIN"}""", headers = mapOf("Origin" to "https://evil.example"))
        expectRefused("application/json", "{", 400, malformed, headers = mapOf("Origin" to "https://evil.example"))
    }

    @Test
    fun `a body past 1 MiB cannot be read, 500 without a body`() {
        val h = AuthHarness(rowsOf("token", Duration.ofHours(1)))
        val response = h.post("sign-out", "application/json", "\"" + "x".repeat(1 shl 20) + "\"")
        assertEquals(500 to "", response.status to response.text())
        assertEquals(listOf("auth.body"), h.reports)
    }
}
