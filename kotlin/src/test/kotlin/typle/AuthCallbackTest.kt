package typle

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.TestInstance
import typle.auth.CachePayload
import typle.auth.CookieCache
import typle.auth.GitHubEndpoints
import typle.auth.OAuthClient
import typle.auth.SID_RELOGIN_COOKIE
import typle.auth.codeChallenge
import typle.auth.decodeFormComponent
import typle.auth.expireCookie
import typle.auth.reloginExpire
import typle.auth.stateCookie
import typle.auth.stateIdentifier
import typle.lib.JsObject
import typle.lib.JsonWriter
import typle.server.Database
import typle.server.DatabaseAuthStore
import typle.server.LoginSettings
import typle.server.Response
import typle.server.Sessions
import typle.server.execute
import typle.server.query
import java.net.InetSocketAddress
import java.net.URI
import java.security.KeyPair
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// server/internal/web/auth_callback_test.go: the callbacks of the GitHub and Sparklingstadt ID logins run against the test
// database (the rows they make are the point) and fake providers: a GitHub whose token endpoint and /user answer what the
// test sets, and a Sparklingstadt ID like tests/e2e/fakeSid.cjs of typle-r (discovery, an ES256 key set, a token endpoint
// that checks the client (client_secret_basic) and the PKCE verifier and answers an ID token with the login's nonce).

private const val SIGNIN_PAGE = "$testBase/signin"
private const val STATE_COOKIE_NAME = "better-auth.state"
private val stateExpired = expireCookie(stateCookie(false))

/** A request a fake provider got: its method, path, headers (names in lower case) and body. */
class Got(val method: String, val path: String, val headers: Map<String, String>, val body: String)

/** A provider on 127.0.0.1 that answers with handle (status, body as JSON) and keeps the requests it got. */
class RecordingServer(private val handle: RecordingServer.(Got) -> Pair<Int, String>) {
    val got = ArrayList<Got>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/") { exchange ->
            val request = Got(exchange.requestMethod, exchange.requestURI.path,
                exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(", ") },
                exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
            val (status, body) = synchronized(this) {
                got += request
                handle(request)
            }
            val bytes = body.toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
    }

    fun stop() = server.stop(0)
}

/** A login started with sign-in/social: its state, the signed state cookie, and the provider's query. */
private class Login(val state: String, val cookie: String, val query: Map<String, String>)

private fun form(text: String): Map<String, String> =
    text.split('&').filter { it.isNotEmpty() }.associate { decodeFormComponent(it.substringBefore('=')) to decodeFormComponent(it.substringAfter('=', "")) }

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthCallbackTest {
    private val url = System.getenv("TYPLE_TEST_DATABASE_URL")?.ifEmpty { null }
    private val db: Database? by lazy { url?.let(Database::open) }
    private val users = ArrayList<String>()
    private val states = ArrayList<String>()
    private val servers = ArrayList<RecordingServer>()
    private val clock = AtomicReference(Instant.now())

    private fun database(): Database {
        assumeTrue(url != null, "TYPLE_TEST_DATABASE_URL is not set")
        return db!!
    }

    @AfterTest
    fun stopServers() {
        servers.forEach { it.stop() }
        servers.clear()
    }

    @AfterAll
    fun cleanUp() {
        val db = db ?: return
        db.withConnection { c ->
            c.execute("DELETE FROM typle_auth_users WHERE id = ANY(?)", c.createArrayOf("text", users.toTypedArray()))
            c.execute("DELETE FROM typle_auth_verifications WHERE identifier = ANY(?)", c.createArrayOf("text", states.map(::stateIdentifier).toTypedArray()))
        }
        db.source.close()
    }

    private fun advance(d: Duration) = clock.updateAndGet { it.plus(d) }

    /** A handler over the test database with the world's clock, and the login settings given. */
    private fun harness(settings: LoginSettings): AuthHarness {
        clock.set(Instant.now().truncatedTo(ChronoUnit.MILLIS))
        return AuthHarness(DatabaseAuthStore(database()), settings = settings, clock = { clock.get() })
    }

    private fun settings(github: RecordingServer? = null, sid: RecordingServer? = null) = LoginSettings(
        origin = testBase, secret = testSecret, demoLogin = false, secure = false,
        github = github?.let { OAuthClient("github-client", "github-secret") },
        sid = sid?.let { typle.auth.SIDConfig(it.base, "sid-client", "sid-secret") },
        githubEndpoints = github?.let { GitHubEndpoints("${it.base}/login/oauth/authorize", "${it.base}/login/oauth/access_token", "${it.base}/user") }
            ?: GitHubEndpoints.DEFAULT,
    )

    /** user deletes the user id (with its accounts and sessions) when the tests end. */
    private fun user(id: String) = id.also { users += it }

    private fun count(sql: String, vararg args: Any?): Int = database().withConnection { c -> c.query(sql, *args) { r -> r.next(); r.getInt(1) } }

    private data class UserInDb(val name: String, val email: String, val verified: Boolean, val image: String?)

    private fun userRow(id: String): UserInDb? = database().withConnection { c ->
        c.query("SELECT name, email, email_verified, image FROM typle_auth_users WHERE id = ?", id) { r ->
            if (r.next()) UserInDb(r.getString(1), r.getString(2), r.getBoolean(3), r.getString(4)) else null
        }
    }

    /** The user of an account row, how many of its token columns are not NULL, and its scope. */
    private fun account(provider: String, accountId: String): Triple<String?, Int, String?> = database().withConnection { c ->
        c.query("""SELECT user_id, num_nonnulls(access_token, refresh_token, id_token, access_token_expires_at, refresh_token_expires_at), scope
            FROM typle_auth_accounts WHERE provider_id = ? AND account_id = ?""", provider, accountId) { r ->
            if (r.next()) Triple(r.getString(1), r.getInt(2), r.getString(3)) else Triple(null, 0, null)
        }
    }

    private fun sessions(userId: String) = count("SELECT count(*) FROM typle_auth_sessions WHERE user_id = ?", userId)

    private fun verifications(state: String) = count("SELECT count(*) FROM typle_auth_verifications WHERE identifier = ?", stateIdentifier(state))

    private fun start(h: AuthHarness, body: String): Login {
        val response = h.post("sign-in/social", "application/json", body)
        assertEquals(200, response.status, response.text())
        val location = assertNotNull(response.header("Location"))
        val query = (URI(location).rawQuery ?: "").split('&').associate { decodeFormComponent(it.substringBefore('=')) to decodeFormComponent(it.substringAfter('=', "")) }
        val state = query.getValue("state")
        states += state
        val cookie = setCookies(response, STATE_COOKIE_NAME).single().removePrefix("$STATE_COOKIE_NAME=").substringBefore(';')
        return Login(state, cookie, query)
    }

    /**
     * The provider sending the browser back: GET /api/auth/callback/<provider>?<query>, with the state cookie of l (when l
     * is not null) and the other cookies.
     */
    private fun AuthHarness.back(provider: String, query: String, l: Login?, cookies: Map<String, String> = emptyMap()): Response {
        val all = LinkedHashMap<String, String>()
        if (l != null) all[STATE_COOKIE_NAME] = l.cookie
        all.putAll(cookies)
        return request("GET", "callback/$provider?$query", all)
    }

    /** A 302 to location with an empty JSON body, as better-call answers c.redirect, and (when not null) these Set-Cookie values in order. */
    private fun expectRedirect(response: Response, location: String, vararg cookies: String, checkCookies: Boolean = true) {
        assertEquals(302 to location, response.status to response.header("Location"), response.text())
        assertEquals("", response.text())
        assertEquals("application/json", response.header("Content-Type"))
        if (checkCookies) assertEquals(cookies.toList(), allSetCookies(response))
    }

    /** The cookies of a login that went through (the state cookie removed, then the session's); answers the cached session. */
    private fun expectSignedIn(response: Response, location: String, userId: String): CachePayload {
        expectRedirect(response, location, checkCookies = false)
        val got = allSetCookies(response)
        assertTrue(got.size >= 3 && got[0] == stateExpired && got[1].startsWith("$tokenCookie=") &&
            got[1].endsWith("; Max-Age=2592000; Path=/; HttpOnly; SameSite=Lax") && got[2].startsWith("$dataCookie="), "Set-Cookie = $got")
        val value = { name: String -> setCookies(response, name).single().removePrefix("$name=").substringBefore(';') }
        val payload = assertNotNull(CookieCache.decode(value(dataCookie), testSecret, Instant.now()))
        assertEquals(userId to userId, payload.user.id to payload.session.userId)
        assertEquals(payload.session.token, Sessions.token(value(tokenCookie), testSecret))
        return payload
    }

    // --- GitHub ---

    private class GithubState {
        var tokenAnswer = """{"access_token":"gho_t","token_type":"bearer","scope":""}"""
        var tokenStatus = 200
        var profile = ""
        var userStatus = 200
    }

    private fun fakeGithub(state: GithubState) = RecordingServer { got ->
        when {
            got.method == "POST" && got.path == "/login/oauth/access_token" -> state.tokenStatus to state.tokenAnswer
            got.method == "GET" && got.path == "/user" -> state.userStatus to state.profile
            else -> 404 to "{}"
        }
    }.also { servers += it }

    private fun randomGithubId() = (Random.nextLong() ushr 12).toString()

    private fun randomSub() = "kt" + Random.nextBytes(8).joinToString("") { "%02x".format(it) }

    @Test
    fun `TestGithubCallbackMakesTheUserWithoutTheAddress`() {
        val gh = GithubState()
        val github = fakeGithub(gh)
        val h = harness(settings(github = github))
        val id = randomGithubId()
        val userId = user("github:$id")
        gh.profile = """{"id":$id,"login":"ann","name":"","avatar_url":"https://a/1","email":"ann@example.test"}"""

        val l = start(h, """{"provider":"github","callbackURL":"/play","errorCallbackURL":"/signin"}""")
        val payload = expectSignedIn(h.back("github", "code=c1&state=${l.state}", l), "/play", userId)
        assertEquals("ann" to "$userId@users.invalid", payload.user.name to payload.user.email)

        // The code went to GitHub as authorizationCodeRequest sends it, with the verifier of the login's challenge.
        val tokenRequests = github.got.filter { it.path == "/login/oauth/access_token" }
        assertEquals(1, tokenRequests.size)
        val verifier = form(tokenRequests[0].body).getValue("code_verifier")
        assertEquals(l.query["code_challenge"], codeChallenge(verifier))
        assertEquals("grant_type=authorization_code&code=c1&code_verifier=$verifier&redirect_uri=" +
            "http%3A%2F%2Flocalhost%3A3000%2Fapi%2Fauth%2Fcallback%2Fgithub&client_id=github-client&client_secret=github-secret", tokenRequests[0].body)
        assertEquals("application/json", tokenRequests[0].headers["accept"])
        assertEquals("application/x-www-form-urlencoded", tokenRequests[0].headers["content-type"])
        val userRequests = github.got.filter { it.path == "/user" }
        assertEquals(1, userRequests.size)
        assertEquals("Bearer gho_t" to "better-auth", userRequests[0].headers["authorization"] to userRequests[0].headers["user-agent"])

        // The user: its ID from GitHub's, the address made up from it (GitHub's is not read), named by the login.
        assertEquals(UserInDb("ann", "$userId@users.invalid", true, "https://a/1"), userRow(userId))
        assertEquals(Triple(userId, 0, ""), account("github", id))
        assertEquals(1 to 0, sessions(userId) to verifications(l.state))
        val expires = database().withConnection { c ->
            c.query("SELECT expires_at FROM typle_auth_sessions WHERE user_id = ?", userId) { r -> r.next(); r.getObject(1, OffsetDateTime::class.java).toInstant() }
        }
        assertEquals(clock.get().plus(Duration.ofDays(30)), expires)
    }

    @Test
    fun `TestGithubCallbackUpdatesTheNameButNotTheAddress`() {
        val gh = GithubState()
        val h = harness(settings(github = fakeGithub(gh)))
        val id = randomGithubId()
        val userId = user("github:$id")
        gh.profile = """{"id":$id,"login":"ann","name":"Ann","avatar_url":"https://a/1"}"""
        val body = """{"provider":"github","callbackURL":"/play","newUserCallbackURL":"/welcome"}"""

        // A new user goes to newUserCallbackURL, a known one to callbackURL.
        var l = start(h, body)
        expectSignedIn(h.back("github", "code=c&state=${l.state}", l), "/welcome", userId)
        gh.profile = """{"id":$id,"login":"ann","name":" Ann Lee ","avatar_url":"https://a/2"}"""
        database().withConnection { it.execute("UPDATE typle_auth_users SET updated_at = now() - interval '1 day' WHERE id = ?", userId) }
        l = start(h, body)
        val payload = expectSignedIn(h.back("github", "code=c&state=${l.state}", l), "/play", userId)
        assertEquals("Ann Lee" to "https://a/2", payload.user.name to payload.user.image)
        assertEquals(UserInDb("Ann Lee", "$userId@users.invalid", true, "https://a/2"), userRow(userId))
        assertEquals(1, count("SELECT count(*) FROM typle_auth_users WHERE id = ? AND updated_at > now() - interval '1 minute'", userId), "updated_at was not moved")
        val (owner, tokens) = account("github", id)
        assertEquals(Triple(userId, 0, 2), Triple(owner, tokens, sessions(userId)))
    }

    @Test
    fun `TestCallbackStateChecks`() {
        val gh = GithubState()
        val github = fakeGithub(gh)
        val h = harness(settings(github = github))
        val id = randomGithubId()
        val userId = user("github:$id")
        gh.profile = """{"id":$id,"login":"ann","avatar_url":"https://a/1"}"""
        val body = """{"provider":"github","callbackURL":"/play","errorCallbackURL":"/oops"}"""

        // No state: the error page of onAPIError (AUTH_URL's /signin). Nor a state that is no verification row.
        expectRedirect(h.back("github", "code=c", null), "$SIGNIN_PAGE?error=state_not_found")
        expectRedirect(h.back("github", "code=c&state=", null), "$SIGNIN_PAGE?error=state_not_found")
        expectRedirect(h.back("github", "code=c&state=nothing", null), "$SIGNIN_PAGE?error=state_mismatch")
        // A query the schema refuses (a name twice).
        expectRedirect(h.back("github", "code=c&code=d&state=x", null), "$SIGNIN_PAGE?error=invalid_callback_request")

        // Without the state cookie, or with another one, the state's errorURL; the row stays for the browser that has the
        // cookie (Better Auth deletes it only once the cookie checks out).
        var l = start(h, body)
        expectRedirect(h.back("github", "code=c&state=${l.state}", null), "/oops?error=state_mismatch")
        expectRedirect(h.back("github", "code=c&state=${l.state}", Login("", Sessions.sign("another", testSecret), emptyMap())), "/oops?error=state_mismatch")
        expectRedirect(h.back("github", "code=c&state=${l.state}", Login("", l.state, emptyMap())), "/oops?error=state_mismatch")
        assertEquals(1 to 0, verifications(l.state) to sessions(userId))
        expectSignedIn(h.back("github", "code=c&state=${l.state}", l), "/play", userId)
        // Once: the same state again is no row.
        expectRedirect(h.back("github", "code=c&state=${l.state}", l), "$SIGNIN_PAGE?error=state_mismatch")

        // 10 minutes later the state has ended: its row and cookie go, and the login fails.
        l = start(h, body)
        advance(Duration.ofMinutes(11))
        expectRedirect(h.back("github", "code=c&state=${l.state}", l), "/oops?error=state_mismatch", stateExpired)
        assertEquals(0 to 1, verifications(l.state) to sessions(userId))

        // The provider's error, with its description; then a callback without a code. Each takes its state.
        l = start(h, body)
        expectRedirect(h.back("github", "state=${l.state}&error=access_denied&error_description=The+user+said+no", l),
            "/oops?error=access_denied&error_description=The+user+said+no", stateExpired)
        l = start(h, body)
        expectRedirect(h.back("github", "state=${l.state}", l), "/oops?error=no_code", stateExpired)
        assertEquals(0, verifications(l.state), "the state was kept")
        // Without an errorCallbackURL the error page is onAPIError's.
        l = start(h, """{"provider":"github","callbackURL":"/play"}""")
        expectRedirect(h.back("github", "state=${l.state}", l), "$SIGNIN_PAGE?error=no_code", stateExpired)

        // GitHub refuses the code (it answers 200 with an error): invalid_code. It does not answer the profile:
        // unable_to_get_user_info.
        gh.tokenAnswer = """{"error":"bad_verification_code"}"""
        l = start(h, body)
        expectRedirect(h.back("github", "code=c&state=${l.state}", l), "/oops?error=invalid_code", stateExpired)
        gh.tokenAnswer = """{"access_token":"t"}"""
        gh.tokenStatus = 500
        l = start(h, body)
        expectRedirect(h.back("github", "code=c&state=${l.state}", l), "/oops?error=invalid_code", stateExpired)
        gh.tokenStatus = 200
        gh.userStatus = 401
        l = start(h, body)
        expectRedirect(h.back("github", "code=c&state=${l.state}", l), "/oops?error=unable_to_get_user_info", stateExpired)
        // A profile githubUser throws on: 500 without a body.
        gh.userStatus = 200
        gh.profile = """{"id":$id,"name":5}"""
        l = start(h, body)
        val response = h.back("github", "code=c&state=${l.state}", l)
        assertEquals(500 to "", response.status to response.text())
        assertEquals(emptyList(), allSetCookies(response))
        assertEquals(1, sessions(userId))

        // A provider that is not configured is found only after the state is read.
        l = start(h, body)
        val unconfigured = AuthHarness(DatabaseAuthStore(database()), settings = settings(), clock = { clock.get() })
        expectRedirect(unconfigured.back("github", "code=c&state=${l.state}", l), "/oops?error=oauth_provider_not_found", stateExpired)
    }

    // A user with the address of the login's account but no account row (made otherwise) is not linked to it
    // (accountLinking is off): account_not_linked, and nothing is made.
    @Test
    fun `TestCallbackDoesNotLinkAnExistingUser`() {
        val gh = GithubState()
        val h = harness(settings(github = fakeGithub(gh)))
        val id = randomGithubId()
        val userId = user("github:$id")
        database().withConnection {
            it.execute("INSERT INTO typle_auth_users (id, name, email, email_verified) VALUES (?, 'Old', ?, true)", userId, "$userId@users.invalid")
        }
        gh.profile = """{"id":$id,"login":"ann"}"""
        var l = start(h, """{"provider":"github","callbackURL":"/play","errorCallbackURL":"/oops"}""")
        expectRedirect(h.back("github", "code=c&state=${l.state}", l), "/oops?error=account_not_linked", stateExpired)
        assertEquals(null to 0, account("github", id).first to sessions(userId))
        // A GitHub id that makes no account ID (typle-r's user-create hook throws): unable_to_create_user.
        gh.profile = """{"id":"abc$id","login":"ann"}"""
        l = start(h, """{"provider":"github","callbackURL":"/play","errorCallbackURL":"/oops"}""")
        expectRedirect(h.back("github", "code=c&state=${l.state}", l), "/oops?error=unable_to_create_user", stateExpired)
        assertNull(account("github", "abc$id").first)
    }

    // --- Sparklingstadt ID ---

    /** What the fake Sparklingstadt ID answers: its key set's key, what signs the ID tokens, the identity, and the login it expects. */
    private class SidState(val key: KeyPair) {
        @Volatile var signer: KeyPair = key
        @Volatile var identity: Map<String, Any?> = emptyMap()
        @Volatile var change: ((MutableMap<String, Any?>) -> Unit)? = null
        @Volatile var nonce = ""
        @Volatile var challenge = ""
    }

    private fun fakeSid(state: SidState) = RecordingServer { got ->
        val issuer = base
        when (got.path) {
            "/.well-known/openid-configuration" -> 200 to """{"issuer":"$issuer","authorization_endpoint":"$issuer/authorize","token_endpoint":"$issuer/token",""" +
                """"jwks_uri":"$issuer/jwks","userinfo_endpoint":"$issuer/userinfo","id_token_signing_alg_values_supported":["ES256"]}"""
            "/jwks" -> 200 to Jwt.setOf(Jwt.jwkOf(state.key, "e2e").apply { put("alg", "ES256"); put("use", "sig") })
            "/token" -> {
                val f = form(got.body)
                when {
                    got.headers["authorization"] != "Basic " + Base64.getEncoder().encodeToString("sid-client:sid-secret".toByteArray()) ->
                        401 to """{"error":"invalid_client"}"""
                    f["code"] != "good" || codeChallenge(f["code_verifier"] ?: "") != state.challenge || f["redirect_uri"] != "$testBase/api/auth/callback/sid" ->
                        400 to """{"error":"invalid_grant"}"""
                    else -> {
                        val now = Instant.now().epochSecond
                        val claims = linkedMapOf<String, Any?>("iss" to issuer, "aud" to "sid-client", "iat" to now, "exp" to now + 300, "auth_time" to now,
                            "nonce" to state.nonce)
                        claims.putAll(state.identity)
                        state.change?.invoke(claims)
                        val token = Jwt.sign(state.signer, mapOf("alg" to "ES256", "kid" to "e2e", "typ" to "JWT"), claims)
                        200 to JsonWriter.stringify(JsObject().apply { put("access_token", "at"); put("token_type", "Bearer"); put("expires_in", 300); put("id_token", token) })
                    }
                }
            }
            else -> 404 to """{"error":"not_found"}"""
        }
    }.also { servers += it }

    /** Starts a Sparklingstadt ID login as typle-r's E2E does, and comes back from the fake with its code and iss. */
    private fun sidLogin(h: AuthHarness, server: RecordingServer, state: SidState, cookies: Map<String, String> = emptyMap()): Response {
        val l = start(h, """{"provider":"sid","callbackURL":"/home","errorCallbackURL":"/signin"}""")
        state.nonce = l.query.getValue("nonce")
        state.challenge = l.query.getValue("code_challenge")
        return h.back("sid", "code=good&state=${l.state}&iss=" + java.net.URLEncoder.encode(server.base, Charsets.UTF_8), l, cookies)
    }

    @Test
    fun `TestSidCallbackMakesSidSub`() {
        val s = SidState(Jwt.ecKey())
        val server = fakeSid(s)
        val h = harness(settings(sid = server))
        val sub = randomSub()
        val userId = user("sid:$sub")
        s.identity = mapOf("sub" to sub, "email" to "$sub@example.test", "email_verified" to true, "name" to "Ann")

        val payload = expectSignedIn(sidLogin(h, server, s), "/home", userId)
        assertEquals("Ann" to null, payload.user.name to payload.user.image)
        // The client is in HTTP Basic, not in the body.
        val token = server.got.first { it.path == "/token" }.body
        assertEquals("grant_type=authorization_code&code=good&code_verifier=${form(token)["code_verifier"]}&redirect_uri=" +
            "http%3A%2F%2Flocalhost%3A3000%2Fapi%2Fauth%2Fcallback%2Fsid", token)
        // The real address is not kept: the user has the one made up from its ID, and no image.
        assertEquals(UserInDb("Ann", "$userId@users.invalid", true, null), userRow(userId))
        val (owner, tokens) = account("sid", sub)
        assertEquals(Triple(userId, 0, 1), Triple(owner, tokens, sessions(userId)))

        // A blank name: sidUser names the user after the address before @, which the user then takes.
        s.identity = s.identity + ("name" to " ")
        expectSignedIn(sidLogin(h, server, s), "/home", userId)
        assertEquals(sub, userRow(userId)?.name)
    }

    @Test
    fun `TestSidCallbackOfALinkedSubOpensThatUser`() {
        val s = SidState(Jwt.ecKey())
        val server = fakeSid(s)
        val h = harness(settings(sid = server))
        val sub = randomSub()
        val linked = user("github:" + randomGithubId())
        user("sid:$sub")
        // As migration 0043 imports the owner: no name yet.
        database().withConnection {
            it.execute("INSERT INTO typle_auth_users (id, name, email, email_verified) VALUES (?, '', ?, true)", linked, "$linked@users.invalid")
            it.execute("INSERT INTO typle_auth_accounts (id, account_id, provider_id, user_id) VALUES (?, ?, 'github', ?), (?, ?, 'sid', ?)",
                "kt-gh-$sub", linked.removePrefix("github:"), linked, "kt-sid-$sub", sub, linked)
        }
        s.identity = mapOf("sub" to sub, "email" to "$sub@example.test", "email_verified" to true, "name" to "Ann")

        expectSignedIn(sidLogin(h, server, s), "/home", linked)
        assertEquals(UserInDb("Ann", "$linked@users.invalid", true, null), userRow(linked))
        assertEquals(0, account("sid", sub).second)
        assertNull(userRow("sid:$sub"), "sid:<sub> was made")
    }

    @Test
    fun `TestSidCallbackRefusesBadIDTokens`() {
        val s = SidState(Jwt.ecKey())
        val server = fakeSid(s)
        val h = harness(settings(sid = server))
        val sub = randomSub()
        val userId = user("sid:$sub")
        s.identity = mapOf("sub" to sub, "email" to "$sub@example.test", "email_verified" to true, "name" to "Ann")
        val other = Jwt.ecKey()

        for ((name, case) in mapOf<String, Pair<KeyPair?, (MutableMap<String, Any?>) -> Unit>>(
            "signed by another key" to (other to {}),
            "another iss" to (null to { c -> c["iss"] = "https://evil.example" }),
            "another aud" to (null to { c -> c["aud"] = "other-client" }),
            "exp passed" to (null to { c -> c["exp"] = Instant.now().epochSecond - 60 }),
            "another nonce" to (null to { c -> c["nonce"] = "another" }),
            "address not confirmed" to (null to { c -> c["email_verified"] = false }),
            "sub of another form" to (null to { c -> c["sub"] = "Not-A-Sub" }),
        )) {
            s.signer = case.first ?: s.key
            s.change = case.second
            // A refused login keeps the relogin cookie.
            expectRedirect(sidLogin(h, server, s, mapOf(SID_RELOGIN_COOKIE to "1")), "/signin?error=unable_to_get_user_info", stateExpired)
            assertNull(userRow(userId), "$name: the user was made")
            assertEquals(0 to 0, count("SELECT count(*) FROM typle_auth_accounts WHERE provider_id = 'sid' AND account_id = ?", sub) to sessions(userId), name)
        }

        // The iss the ID server sends back must be its issuer (RFC 9207); the code is not even exchanged.
        s.signer = s.key
        s.change = null
        val before = server.got.count { it.path == "/token" }
        var l = start(h, """{"provider":"sid","callbackURL":"/home","errorCallbackURL":"/signin"}""")
        s.nonce = l.query.getValue("nonce")
        s.challenge = l.query.getValue("code_challenge")
        expectRedirect(h.back("sid", "code=good&state=${l.state}&iss=https%3A%2F%2Fevil.example", l), "/signin?error=issuer_mismatch", stateExpired)
        // A code the ID server refuses: invalid_code.
        l = start(h, """{"provider":"sid","callbackURL":"/home","errorCallbackURL":"/signin"}""")
        s.nonce = l.query.getValue("nonce")
        s.challenge = l.query.getValue("code_challenge")
        expectRedirect(h.back("sid", "code=bad&state=${l.state}", l), "/signin?error=invalid_code", stateExpired)
        assertEquals(1 to 0, server.got.count { it.path == "/token" } - before to sessions(userId))
    }

    @Test
    fun `TestSidCallbackRemovesTheReloginCookie`() {
        val s = SidState(Jwt.ecKey())
        val server = fakeSid(s)
        val h = harness(settings(sid = server))
        val sub = randomSub()
        val userId = user("sid:$sub")
        s.identity = mapOf("sub" to sub, "email" to "$sub@example.test", "email_verified" to true, "name" to "Ann")

        var response = sidLogin(h, server, s, mapOf(SID_RELOGIN_COOKIE to "1"))
        expectSignedIn(response, "/home", userId)
        assertEquals("typle-sid-relogin=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax", reloginExpire(false))
        assertEquals(reloginExpire(false), allSetCookies(response).last())
        // Without the cookie nothing is removed.
        response = sidLogin(h, server, s)
        expectSignedIn(response, "/home", userId)
        assertEquals(emptyList(), setCookies(response, SID_RELOGIN_COOKIE))
    }

    // Better Auth's redirectOnError: an error URL that appendQueryParams cannot read throws a TypeError, no APIError: 500
    // without a body. (A state written with an errorURL that is no URL; the login start never writes one.)
    @Test
    fun `an error URL that is no URL is a 500`() {
        val h = harness(settings(github = fakeGithub(GithubState())))
        val l = start(h, """{"provider":"github","callbackURL":"/play"}""")
        database().withConnection {
            it.execute("UPDATE typle_auth_verifications SET value = ? WHERE identifier = ?",
                """{"callbackURL":"/play","codeVerifier":"v","errorURL":"not a url","expiresAt":${clock.get().toEpochMilli() + 60000},"oauthState":"${l.state}"}""",
                stateIdentifier(l.state))
        }
        val response = h.back("github", "state=${l.state}", l)
        assertEquals(500 to "", response.status to response.text())
        assertEquals(emptyList(), allSetCookies(response))
        // A row that is no JSON: internal_server_error at the error page, the row kept (it is read before the cookie).
        val bad = start(h, """{"provider":"github","callbackURL":"/play"}""")
        database().withConnection { it.execute("UPDATE typle_auth_verifications SET value = 'not json' WHERE identifier = ?", stateIdentifier(bad.state)) }
        expectRedirect(h.back("github", "code=c&state=${bad.state}", bad), "$SIGNIN_PAGE?error=internal_server_error")
        assertEquals(1, verifications(bad.state))
    }
}
